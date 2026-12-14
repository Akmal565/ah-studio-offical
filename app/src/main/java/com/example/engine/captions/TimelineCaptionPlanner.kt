package com.example.engine.captions

import com.ahstudio.captions.recognition.CaptionLanguages
import com.ahstudio.captions.segmentation.ReadingSpeedConfig
import com.ahstudio.captions.segmentation.SegmentationOptions
import com.ahstudio.captions.subtitle.SubtitleCue
import com.example.domain.model.AudioClip
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.domain.model.WordTiming
import com.example.domain.model.isCompoundContainer
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

enum class CaptionAudioSourceMode(val displayName: String) {
  AUTO("Auto"),
  VIDEO_TRACK("Video"),
  AUDIO_TRACK("Audio"),
  MIXED("Mixed"),
  SELECTED_CLIP("Selected Clip")
}

enum class CaptionPacingPreset(
  val id: String,
  val label: String,
  val subtitle: String,
  val maxLines: Int,
  val maxCharsPerLine: Int,
  val minDurationUs: Long,
  val maxDurationUs: Long
) {
  DYNAMIC(
    id = "dynamic",
    label = "Dynamic",
    subtitle = "1–3 words",
    maxLines = 1,
    maxCharsPerLine = 18,
    minDurationUs = 450_000L,
    maxDurationUs = 2_600_000L
  ),
  STANDARD(
    id = "standard",
    label = "1 Line",
    subtitle = "Balanced",
    maxLines = 1,
    maxCharsPerLine = 32,
    minDurationUs = 750_000L,
    maxDurationUs = 4_500_000L
  ),
  CLASSIC(
    id = "classic",
    label = "2 Lines",
    subtitle = "Cinema",
    maxLines = 2,
    maxCharsPerLine = 36,
    minDurationUs = 900_000L,
    maxDurationUs = 6_000_000L
  );

  fun toSegmentationOptions(): SegmentationOptions = SegmentationOptions(
    maxLines = maxLines,
    maxCharsPerLine = maxCharsPerLine,
    reading = ReadingSpeedConfig(
      maxCps = 22.0,
      targetCps = 16.0,
      minDurationUs = minDurationUs,
      maxDurationUs = maxDurationUs
    )
  )
}

data class CaptionBuiltInPreset(
  val id: String,
  val name: String,
  val badge: String,
  val subtitleStyle: String,
  val textColor: Long,
  val highlightColor: Long,
  val strokeColor: Long,
  val strokeWidth: Float,
  val hasBackground: Boolean,
  val backgroundColor: Long,
  val backgroundShape: String = "Rounded",
  val cornerRadius: Float = 10f,
  val bgPadding: Float = 10f,
  val hasShadow: Boolean = true,
  val fontSizeSp: Float = 22f,
  val fontWeight: Int = 800,
  val fontFamily: String = "sans-serif",
  val customFontPath: String? = null,
  val animationType: String = "Pop",
  val isAllCaps: Boolean = false
) {
  fun applyTo(clip: TextClip): TextClip {
    val isRtlText = CaptionLanguages.isRtlLanguage(clip.text)
    val resolvedFont = when {
      customFontPath != null -> fontFamily
      isRtlText && fontFamily == "sans-serif" -> "Noto Nastaliq Urdu"
      else -> fontFamily
    }
    val resolvedCustomPath = when {
      customFontPath != null -> customFontPath
      isRtlText && fontFamily == "sans-serif" -> "fonts/urdu/NotoNastaliqUrdu-Regular.ttf"
      else -> null
    }
    return clip.copy(
      subtitleStyle = subtitleStyle,
      textColor = textColor,
      highlightColor = highlightColor,
      strokeColor = strokeColor,
      strokeWidth = strokeWidth,
      hasBackground = hasBackground,
      backgroundColor = backgroundColor,
      backgroundShape = backgroundShape,
      cornerRadius = cornerRadius,
      bgPadding = bgPadding,
      hasShadow = hasShadow,
      fontSizeSp = fontSizeSp,
      fontWeight = fontWeight,
      fontFamily = resolvedFont,
      customFontPath = resolvedCustomPath,
      lineSpacing = if (isRtlText) max(clip.lineSpacing, 1.4f) else 1.15f,
      animationType = animationType,
      isAllCaps = if (isRtlText) false else isAllCaps,
      posY = if (clip.posY == 0f) 0.62f else clip.posY
    )
  }
}

object CaptionStyleCatalog {
  val BUILT_IN_PRESETS: List<CaptionBuiltInPreset> = listOf(
    CaptionBuiltInPreset(
      id = "preset_karaoke_glow",
      name = "Karaoke Glow",
      badge = "WORD",
      subtitleStyle = "HighlightWord",
      textColor = 0xFFFFFFFFL,
      highlightColor = 0xFFFFEB3BL,
      strokeColor = 0xFF000000L,
      strokeWidth = 3.2f,
      hasBackground = false,
      backgroundColor = 0x99000000L,
      fontSizeSp = 22f,
      fontWeight = 800,
      animationType = "Pop"
    ),
    CaptionBuiltInPreset(
      id = "preset_karaoke_fill",
      name = "Karaoke Fill",
      badge = "FILL",
      subtitleStyle = "Karaoke",
      textColor = 0xFFFFFFFFL,
      highlightColor = 0xFF00E5FFL,
      strokeColor = 0xFF000000L,
      strokeWidth = 3.0f,
      hasBackground = false,
      backgroundColor = 0x99000000L,
      fontSizeSp = 22f,
      fontWeight = 800,
      animationType = "Fade"
    ),
    CaptionBuiltInPreset(
      id = "preset_word_box",
      name = "Word Box",
      badge = "BOX",
      subtitleStyle = "WordBox",
      textColor = 0xFFFFFFFFL,
      highlightColor = 0xFF10B981L,
      strokeColor = 0xFF000000L,
      strokeWidth = 2.0f,
      hasBackground = false,
      backgroundColor = 0x99000000L,
      fontSizeSp = 22f,
      fontWeight = 800,
      animationType = "Pop"
    ),
    CaptionBuiltInPreset(
      id = "preset_single_word",
      name = "Viral 1-Word",
      badge = "REELS",
      subtitleStyle = "SingleWord",
      textColor = 0xFFFFEB3BL,
      highlightColor = 0xFFFFEB3BL,
      strokeColor = 0xFF000000L,
      strokeWidth = 4.0f,
      hasBackground = false,
      backgroundColor = 0x00000000L,
      fontSizeSp = 27f,
      fontWeight = 900,
      animationType = "Pop",
      isAllCaps = true
    ),
    CaptionBuiltInPreset(
      id = "preset_classic_pill",
      name = "Classic Pill",
      badge = "CLEAN",
      subtitleStyle = "Classic",
      textColor = 0xFFFFFFFFL,
      highlightColor = 0xFFFFEB3BL,
      strokeColor = 0xFF000000L,
      strokeWidth = 1.2f,
      hasBackground = true,
      backgroundColor = 0xBF000000L,
      backgroundShape = "Pill",
      cornerRadius = 16f,
      bgPadding = 12f,
      fontSizeSp = 20f,
      fontWeight = 700,
      animationType = "Fade"
    ),
    CaptionBuiltInPreset(
      id = "preset_bold_stroke",
      name = "Bold Stroke",
      badge = "BOLD",
      subtitleStyle = "Bold",
      textColor = 0xFFFFFFFFL,
      highlightColor = 0xFFFFEB3BL,
      strokeColor = 0xFF000000L,
      strokeWidth = 4.0f,
      hasBackground = false,
      backgroundColor = 0xCC000000L,
      fontSizeSp = 23f,
      fontWeight = 900,
      animationType = "Slide Up"
    ),
    CaptionBuiltInPreset(
      id = "preset_urdu_nastaliq",
      name = "Urdu Nastaliq",
      badge = "اردو",
      subtitleStyle = "HighlightWord",
      textColor = 0xFFFFFFFFL,
      highlightColor = 0xFFFFEB3BL,
      strokeColor = 0xFF000000L,
      strokeWidth = 2.8f,
      hasBackground = true,
      backgroundColor = 0xA6000000L,
      backgroundShape = "Rounded",
      cornerRadius = 12f,
      bgPadding = 12f,
      fontSizeSp = 22f,
      fontWeight = 700,
      fontFamily = "Noto Nastaliq Urdu",
      customFontPath = "fonts/urdu/NotoNastaliqUrdu-Regular.ttf",
      animationType = "Fade"
    )
  )

  fun findById(id: String?): CaptionBuiltInPreset? =
    BUILT_IN_PRESETS.firstOrNull { it.id == id }
}

data class PlannedAudioSegment(
  val clipId: String,
  val uri: String,
  val timelineStartMs: Long,
  val durationMs: Long,
  val sourceStartMs: Long,
  val sourceEndMs: Long,
  val speed: Float
) {
  val sourceStartUs: Long get() = sourceStartMs.coerceAtLeast(0L) * 1000L
  val sourceEndUs: Long
    get() {
      val effectiveSpeed = if (speed > 0.05f) speed else 1f
      val computedEnd = sourceStartMs.coerceAtLeast(0L) + (durationMs.coerceAtLeast(1L) * effectiveSpeed).toLong()
      val endMs = if (sourceEndMs > sourceStartMs) sourceEndMs else computedEnd
      val saneEndMs = max(endMs, sourceStartMs + 1L)
      // A stale/degenerate trim window (project restore with sourceEnd <= sourceStart, zero-duration
      // import metadata) used to hand the engine a few milliseconds of audio that always transcribed
      // to "Decoded audio: 0.0s / Speech regions: 0 / Words recognized: 0". Such windows now decode
      // the FULL source audio instead (Long.MAX_VALUE is the engine's full-window convention: the
      // engine clamps to the probed media duration and skips the trim-timestamp shift).
      val windowMs = saneEndMs - sourceStartMs
      return if (windowMs < MIN_CAPTION_WINDOW_MS) Long.MAX_VALUE else saneEndMs * 1000L
    }

  companion object {
    /** Windows shorter than this are treated as stale/degenerate trim metadata, not real user trims. */
    const val MIN_CAPTION_WINDOW_MS = 250L
  }
}

object TimelineCaptionPlanner {

  private fun VideoClip.isSpokenVideoCandidate(): Boolean =
    uri.isNotBlank() &&
      !isCompoundContainer() &&
      !mimeType.startsWith("image/", ignoreCase = true) &&
      freezeFrameAtMs == null &&
      hasAudio

  private fun VideoClip.toPlannedSegment(): PlannedAudioSegment = PlannedAudioSegment(
    clipId = id,
    uri = uri,
    timelineStartMs = timelineStartMs,
    durationMs = durationMs,
    sourceStartMs = sourceStartMs,
    sourceEndMs = sourceEndMs,
    speed = speed
  )

  private fun AudioClip.toPlannedSegment(): PlannedAudioSegment = PlannedAudioSegment(
    clipId = id,
    uri = uri,
    timelineStartMs = timelineStartMs,
    durationMs = durationMs,
    sourceStartMs = sourceStartMs,
    sourceEndMs = sourceEndMs,
    speed = speed
  )

  /**
   * Resolves ordered timeline segments to transcribe according to [mode].
   *
   * ## Muted-clip source policy (explicit)
   * A clip's `isMuted` flag is a PREVIEW-MIX decision — it silences the clip in the preview/edit
   * mix — but the clip's ORIGINAL audio track is still real recorded content that the user may
   * want captions for. Therefore:
   *  - [CaptionAudioSourceMode.AUTO] uses all main-track videos with original audio in timeline
   *    order, including muted clips, before falling back to audio tracks;
   *  - [CaptionAudioSourceMode.VIDEO_TRACK] / [CaptionAudioSourceMode.AUDIO_TRACK] are EXPLICIT
   *    source selections: mute never rejects a clip there;
   *  - [CaptionAudioSourceMode.MIXED] interleaves every audio-bearing clip (video, overlay,
   *    audio track) in playback order, again ignoring mute.
   */
  fun planSegments(
    timeline: Timeline,
    mode: CaptionAudioSourceMode = CaptionAudioSourceMode.AUTO,
    selectedClipId: String? = null
  ): List<PlannedAudioSegment> {
    return when (mode) {
      CaptionAudioSourceMode.SELECTED_CLIP -> {
        if (!selectedClipId.isNullOrBlank()) {
          timeline.videoClips.firstOrNull { it.id == selectedClipId && it.isSpokenVideoCandidate() }
            ?.let { return listOf(it.toPlannedSegment()) }
          timeline.overlayClips.firstOrNull { it.id == selectedClipId && it.isSpokenVideoCandidate() }
            ?.let { return listOf(it.toPlannedSegment()) }
          timeline.audioClips.firstOrNull { it.id == selectedClipId && it.uri.isNotBlank() }
            ?.let { return listOf(it.toPlannedSegment()) }
        }
        // Fallback if no spoken clip is currently selected
        planSegments(timeline, CaptionAudioSourceMode.AUTO, null)
      }

      CaptionAudioSourceMode.VIDEO_TRACK -> {
        // Explicit source selection: mute is a preview-mix flag and must not reject the clip.
        val mainTrackVideos = timeline.videoClips
          .filter { it.isSpokenVideoCandidate() }
          .sortedBy { it.timelineStartMs }
          .map { it.toPlannedSegment() }
        if (mainTrackVideos.isNotEmpty()) {
          mainTrackVideos
        } else {
          timeline.overlayClips
            .filter { it.isSpokenVideoCandidate() }
            .sortedBy { it.timelineStartMs }
            .map { it.toPlannedSegment() }
        }
      }

      CaptionAudioSourceMode.AUDIO_TRACK -> {
        // Explicit source selection: every audio clip qualifies, muted or not.
        timeline.audioClips
          .filter { it.uri.isNotBlank() }
          .sortedBy { it.timelineStartMs }
          .map { it.toPlannedSegment() }
      }

      CaptionAudioSourceMode.MIXED -> {
        // Mixed Timeline Audio: every audio-bearing clip in playback order — video original audio,
        // overlay audio and separate audio tracks interleave by timeline position.
        val mixed = ArrayList<Triple<Long, Int, PlannedAudioSegment>>()
        timeline.videoClips.filter { it.isSpokenVideoCandidate() }
          .forEach { mixed += Triple(it.timelineStartMs, 0, it.toPlannedSegment()) }
        timeline.overlayClips.filter { it.isSpokenVideoCandidate() }
          .forEach { mixed += Triple(it.timelineStartMs, 1, it.toPlannedSegment()) }
        timeline.audioClips.filter { it.uri.isNotBlank() }
          .forEach { mixed += Triple(it.timelineStartMs, 2, it.toPlannedSegment()) }
        mixed.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }
      }

      CaptionAudioSourceMode.AUTO -> {
        val speechLaneIndices = timeline.audioLaneRoles
          .filter { it.role.isSpeech }
          .map { it.trackIndex }
          .toSet()

        // Voiceover/dialogue is preferred over generic audio when no main-track video exists.
        val explicitVoiceovers = timeline.audioClips.filter {
          it.uri.isNotBlank() && !it.isMuted && (it.isVoiceOver || it.trackIndex in speechLaneIndices)
        }
        // 2. Video ORIGINAL audio — muted clips keep their place (see the muted-clip policy above):
        //    the original recording is the caption content, the mute only gates the preview mix.
        val videos = timeline.videoClips.filter { it.isSpokenVideoCandidate() }
        val unmutedOverlays = timeline.overlayClips.filter { it.isSpokenVideoCandidate() && !it.isMuted }

        when {
          videos.isNotEmpty() -> {
            videos.sortedBy { it.timelineStartMs }.map { it.toPlannedSegment() }
          }
          explicitVoiceovers.isNotEmpty() -> {
            explicitVoiceovers.sortedBy { it.timelineStartMs }.map { it.toPlannedSegment() }
          }
          unmutedOverlays.isNotEmpty() -> {
            unmutedOverlays.sortedBy { it.timelineStartMs }.map { it.toPlannedSegment() }
          }
          else -> {
            // Slideshow / muted-video + audio track, or muted video fallback
            val unmutedAudio = timeline.audioClips.filter { it.uri.isNotBlank() && !it.isMuted }
            if (unmutedAudio.isNotEmpty()) {
              unmutedAudio.sortedBy { it.timelineStartMs }.map { it.toPlannedSegment() }
            } else {
              val anyVideo = timeline.videoClips.filter { it.isSpokenVideoCandidate() }
              if (anyVideo.isNotEmpty()) {
                anyVideo.sortedBy { it.timelineStartMs }.map { it.toPlannedSegment() }
              } else {
                timeline.audioClips.filter { it.uri.isNotBlank() }
                  .sortedBy { it.timelineStartMs }
                  .map { it.toPlannedSegment() }
              }
            }
          }
        }
      }
    }
  }

  /**
   * Maps a file-relative caption `[fileStartMs, fileStartMs + fileDurationMs)` onto project
   * timeline coordinates through [segment], respecting trim (`sourceStartMs..sourceEndMs`),
   * timeline placement (`timelineStartMs`), and playback `speed`.
   *
   * Single canonical implementation of caption -> timeline mapping: both offline pipelines
   * (AIToolsService and the speaker path in StudioViewModel) resolve through this core, so the
   * previously duplicated copies (300 ms vs 200 ms minimum-span rules) cannot drift apart.
   */
  fun mapFileSpanToTimeline(
    fileStartMs: Long,
    fileDurationMs: Long,
    clipStartMs: Long,
    sourceStartMs: Long,
    sourceEndMs: Long,
    clipDurationMs: Long,
    speed: Float,
  ): Pair<Long, Long>? {
    val safeSpeed = if (speed > 0.05f) speed else 1f
    val clipEndProject = clipStartMs + clipDurationMs.coerceAtLeast(0L)
    val sourceStart = sourceStartMs.coerceAtLeast(0L)
    val sourceEnd = sourceEndMs.coerceAtLeast(sourceStart + 1L)
    val projectStart = clipStartMs + ((fileStartMs - sourceStart).toDouble() / safeSpeed).toLong()
    val projectEnd = clipStartMs +
      ((min(fileStartMs + fileDurationMs, sourceEnd) - sourceStart).toDouble() / safeSpeed).toLong()

    if (projectEnd - projectStart < 300L || projectEnd <= clipStartMs || projectStart >= clipEndProject) {
      return null
    }
    val clampedStart = projectStart.coerceIn(
      clipStartMs,
      (clipEndProject - 300L).coerceAtLeast(clipStartMs)
    )
    val clampedEnd = projectEnd.coerceAtMost(clipEndProject)
    if (clampedEnd - clampedStart < 300L) return null
    return clampedStart to (clampedEnd - clampedStart)
  }

  /** Segment-aware overload used by verification tests and the offline pipelines. */
  fun mapFileSpanToTimeline(
    fileStartMs: Long,
    fileDurationMs: Long,
    segment: PlannedAudioSegment
  ): Pair<Long, Long>? = mapFileSpanToTimeline(
    fileStartMs,
    fileDurationMs,
    clipStartMs = segment.timelineStartMs,
    sourceStartMs = segment.sourceStartMs,
    sourceEndMs = segment.sourceEndUs / 1000L,
    clipDurationMs = segment.durationMs,
    speed = segment.speed
  )

  /**
   * Resolves slight overlaps across consecutive caption clips so captions on a single track
   * never visually collide at transition boundaries.
   */
  fun resolveNonOverlappingTimelineClips(clips: List<TextClip>): List<TextClip> {
    if (clips.size <= 1) return clips
    val sorted = clips.sortedBy { it.timelineStartMs }
    val out = ArrayList<TextClip>(sorted.size)
    for (i in sorted.indices) {
      val cur = sorted[i]
      val nextStart = sorted.getOrNull(i + 1)?.timelineStartMs ?: Long.MAX_VALUE
      val maxEnd = nextStart - 20L
      val curEnd = cur.timelineStartMs + cur.durationMs
      if (curEnd > maxEnd && maxEnd - cur.timelineStartMs >= 200L) {
        out += cur.copy(durationMs = maxEnd - cur.timelineStartMs)
      } else {
        out += cur
      }
    }
    return out
  }

  /** Presentation-only estimates, not acoustic word alignment. Never extend beyond the clip. */
  fun estimatedWordTimings(text: String, durationMs: Long): List<WordTiming> {
    val tokens = text.split(Regex("\\s+")).filter { it.isNotBlank() }
    if (tokens.isEmpty() || durationMs < tokens.size) return emptyList()
    return tokens.mapIndexed { index, token ->
      val start = durationMs * index / tokens.size
      val end = durationMs * (index + 1) / tokens.size
      WordTiming(word = token, startMs = start, durationMs = end - start)
    }
  }

  /**
   * Converts imported SRT / VTT / ASS / TXT [SubtitleCue]s into timeline [TextClip]s with
   * proportional [WordTiming]s and preset styling.
   */
  fun cuesToTextClips(
    cues: List<SubtitleCue>,
    preset: CaptionBuiltInPreset = CaptionStyleCatalog.BUILT_IN_PRESETS.first()
  ): List<TextClip> {
    return cues.mapNotNull { cue ->
      val text = cue.lines.joinToString("\n").trim()
      if (text.isEmpty()) return@mapNotNull null
      val startMs = (cue.startUs / 1000L).coerceAtLeast(0L)
      val endMs = cue.endUs / 1000L
      if (endMs <= startMs) return@mapNotNull null
      val durMs = endMs - startMs
      val words = estimatedWordTimings(text, durMs)
      val base = TextClip(
        id = UUID.randomUUID().toString(),
        text = text,
        timelineStartMs = startMs,
        durationMs = durMs,
        words = words,
        posY = 0.62f
      )
      preset.applyTo(base)
    }
  }

  /**
   * Pure-Kotlin atomic batch replacement for Auto Captions on a [Timeline].
   *
   * - Strips every previous auto-generated caption (`autoCaptionRun != null`) so re-generating
   *   captions never stacks duplicate tracks or orphan clips.
   * - Preserves all manually authored user text layers (`autoCaptionRun == null`).
   * - Assigns all newly generated captions to a single fresh text lane (`maxManualTrack + 1`)
   *   stamped with [runId].
   */
  fun replaceAutoCaptionBatchOnTimeline(
    timeline: Timeline,
    clips: List<TextClip>,
    runId: String,
    speakers: List<com.example.domain.model.TimelineSpeaker> = emptyList()
  ): Timeline {
    if (clips.isEmpty()) return timeline
    val manualClips = timeline.textClips.filter { it.autoCaptionRun == null }
    val batchTrackIndex = (manualClips.maxOfOrNull { it.trackIndex } ?: 0) + 1
    val merged = ArrayList<TextClip>(manualClips.size + clips.size)
    merged.addAll(manualClips)
    for (clip in clips) {
      merged.add(clip.copy(trackIndex = batchTrackIndex, autoCaptionRun = runId))
    }
    return timeline.copy(
      textClips = merged,
      captionSpeakers = speakers
    )
  }
}
