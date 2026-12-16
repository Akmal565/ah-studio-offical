package com.example.data.local

import com.example.domain.model.AspectRatio
import com.example.domain.model.AudioClip
import com.example.domain.model.AudioDuckingSettings
import com.example.domain.model.AudioEffectsSettings
import com.example.domain.model.AudioLaneRole
import com.example.domain.model.AudioTrackRole
import com.example.domain.model.ChromaKeySettings
import com.example.domain.model.ClipKeyframe
import com.example.domain.model.CompoundClip
import com.example.domain.model.CropCanvasMode
import com.example.domain.model.CropSettings
import com.example.domain.model.EffectClip
import com.example.domain.model.EffectType
import com.example.domain.model.FilterSettings
import com.example.domain.model.FilterType
import com.example.domain.model.FrameRate
import com.example.domain.model.KeyframeInterpolation
import com.example.domain.model.MaskSettings
import com.example.domain.model.MaskShape
import com.example.domain.model.MarkerType
import com.example.domain.model.NleTrack
import com.example.domain.model.ProjectSettings
import com.example.domain.model.Resolution
import com.example.domain.model.ShapeClip
import com.example.domain.model.SpeedCurve
import com.example.domain.model.SpeedCurvePreset
import com.example.domain.model.SpeedPoint
import com.example.domain.model.StickerAnimationType
import com.example.domain.model.StickerClip
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.TimelineMarker
import com.example.domain.model.TimelineSpeaker
import com.example.domain.model.TrackHeight
import com.example.domain.model.TrackSettings
import com.example.domain.model.TrackType
import com.example.domain.model.Transition
import com.example.domain.model.TransitionType
import com.example.domain.model.VideoAdjustments
import com.example.domain.model.VideoClip
import com.example.domain.model.VoiceEffect
import com.example.domain.model.WordTiming
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * XC-13 format-compatibility tests for the ONE production Timeline JSON stack
 * ([TimelineSerializer]: Moshi + KotlinJsonAdapterFactory, the 15 s autosave / save / template
 * path), to be kept green across any future serialization consolidation.
 *
 * Role inventory of the three JSON mechanisms found in the codebase (XC-13):
 *  1. **Moshi + KotlinJsonAdapterFactory** (`TimelineSerializer`): the ONLY mechanism that
 *     serializes the full `Timeline` / `ProjectPackage` - autosave, manual save, crash
 *     recovery, Firebase templates. This is the production default and the format these
 *     tests pin.
 *  2. **org.json (JSONObject/JSONArray)**: hand-rolled codecs for DIFFERENT formats, not
 *     alternative Timeline encodings - `com.ute.serialization.TextDocumentCodec` (text tool
 *     documents), `FaceEffectClipData` (face clips), `TemplateEngine`, `TextTemplateCatalog`,
 *     `AuthManager`, `GeminiAIProvider`, `PluginManager`, plus the v2 ProjectPackage unwrap
 *     step inside [TimelineSerializer.fromJsonOrNull] itself.
 *  3. **kotlinx.serialization**: separate domain codecs - `ColorStateCodec` (per-clip color
 *     grade), `RetouchStateCodec` (retouch state), and the captions/transcript models
 *     (whisper output, `GeminiTranscriptParser`).
 *
 * Stacks 2 and 3 are load-bearing for their own formats, so consolidating them onto Moshi is
 * not a behavior-neutral delete (XC-13 verdict: PARTIAL). What MUST stay compatible is the
 * Timeline format itself; these tests encode that contract:
 *  - a representative Timeline round-trips through the current stack (parsed-equality, plus
 *    byte-level determinism of the writer);
 *  - a known-good historical autosave JSON (old-schema field subset; missing fields must fall
 *    back to Kotlin defaults) parses to the expected model;
 *  - the v2 ProjectPackage wrapper is unwrapped to the identical inner timeline.
 *
 * Robolectric is required (same as TimelineSerializerSafetyTest): [TimelineSerializer.fromJsonOrNull]
 * uses android.util.Log in its failure paths and org.json.JSONObject for the v2-wrapper unwrap step,
 * neither of which exists on the bare JVM android.jar stubs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TimelineFormatCompatTest {

  /** Historical timeline JSON in the format older app versions wrote (subset of today's schema). */
  private val historicalTimelineJson = """
    {
      "videoClips": [
        {
          "id": "vc1",
          "uri": "file:///videos/a.mp4",
          "name": "Intro",
          "isVideo": true,
          "timelineStartMs": 0,
          "durationMs": 4000,
          "sourceStartMs": 500,
          "sourceEndMs": 4500,
          "speed": 2.0,
          "volume": 0.8,
          "opacity": 0.9,
          "width": 1280,
          "height": 720,
          "keyframes": [
            {
              "id": "kf1",
              "timeMs": 1000,
              "posX": 0.25,
              "scaleX": 1.5,
              "scaleY": 1.5,
              "rotation": 90.0,
              "opacity": 0.5,
              "interpolation": "EASE_IN_OUT",
              "customCurvePoints": [0.25, 0.1, 0.75, 0.9]
            }
          ],
          "speedCurve": {
            "preset": "BULLET_TIME",
            "bezierPoints": [0.4, 0.0, 0.6, 1.0],
            "velocityGraph": [
              {"x": 0.0, "y": 0.5},
              {"x": 1.0, "y": 0.5}
            ]
          },
          "mask": {
            "enabled": true,
            "shape": "CIRCLE",
            "posX": 0.1,
            "width": 0.5,
            "height": 0.5,
            "feather": 0.2
          },
          "trackIndex": 0
        }
      ],
      "audioClips": [
        {
          "id": "ac1",
          "uri": "file:///audio/bed.mp3",
          "title": "Bed",
          "timelineStartMs": 500,
          "durationMs": 3000,
          "sourceEndMs": 3000,
          "volume": 0.5,
          "fadeInMs": 200,
          "fadeOutMs": 300,
          "waveformData": [0.1, 0.5, 0.9],
          "gainDb": -3.5,
          "trackIndex": 1,
          "audioEffects": {
            "noiseReductionDb": 6.0,
            "voiceEffect": "DEEP_VOICE",
            "pitchShiftSemitones": -2.0,
            "normalizeVolume": true
          }
        }
      ],
      "textClips": [
        {
          "id": "tx1",
          "text": "Hello World",
          "timelineStartMs": 1000,
          "durationMs": 2000,
          "fontSizeSp": 32.0,
          "textColor": 4294967295,
          "posY": 0.5,
          "words": [
            {"word": "Hello", "startMs": 1000, "durationMs": 500}
          ]
        }
      ],
      "stickerClips": [
        {
          "id": "st1",
          "emojiOrAsset": "🔥",
          "timelineStartMs": 2000,
          "durationMs": 1500,
          "posX": -0.2,
          "scale": 1.8,
          "animationType": "BOUNCE",
          "trackIndex": 2
        }
      ],
      "effectClips": [
        {
          "id": "ef1",
          "effectType": "GLOW",
          "timelineStartMs": 500,
          "durationMs": 1000,
          "intensity": 0.6,
          "trackIndex": 3
        }
      ],
      "shapeClips": [
        {
          "id": "sh1",
          "shapeType": "STAR",
          "timelineStartMs": 0,
          "durationMs": 2500,
          "width": 320.0,
          "height": 240.0,
          "rotation": 45.0,
          "trackIndex": 1
        }
      ],
      "compoundClips": [
        {
          "id": "cc1",
          "name": "Intro Group",
          "contentDurationMs": 1500,
          "nested": {
            "videoClips": [
              {
                "id": "nested1",
                "uri": "compound://cc1",
                "name": "Nested",
                "durationMs": 1500,
                "sourceEndMs": 1500,
                "mimeType": "application/x-compound-clip"
              }
            ]
          }
        }
      ],
      "transitions": [
        {"id": "tr1", "clipIndexBefore": 0, "type": "FADE", "durationMs": 500}
      ],
      "adjustments": {"brightness": 0.1, "saturation": 1.2},
      "filter": {"type": "NONE", "intensity": 0.8, "enabled": true},
      "canvasBackgroundColor": 4278190080,
      "aspectRatio": "RATIO_16_9",
      "trackSettings": {
        "MAIN_VIDEO": {"type": "MAIN_VIDEO", "isLocked": true, "height": "COMPACT"},
        "AUDIO": {"type": "AUDIO", "isMuted": true}
      },
      "markers": [
        {"id": "mk1", "timeMs": 1200, "label": "drop", "type": "BEAT", "color": 4294956800}
      ],
      "version": 1,
      "captionSpeakers": [{"id": "sp1", "label": "Speaker 1"}],
      "audioLaneRoles": [{"trackIndex": 1, "role": "MUSIC"}],
      "audioDucking": [{"targetTrackIndex": 1}],
      "visualLayerOrder": ["vc1", "tx1"]
    }
  """.trimIndent()

  private fun historicalVideoClip() = VideoClip(
    id = "vc1",
    uri = "file:///videos/a.mp4",
    name = "Intro",
    isVideo = true,
    timelineStartMs = 0L,
    durationMs = 4000L,
    sourceStartMs = 500L,
    sourceEndMs = 4500L,
    speed = 2.0f,
    volume = 0.8f,
    opacity = 0.9f,
    width = 1280,
    height = 720,
    keyframes = listOf(
      ClipKeyframe(
        id = "kf1",
        timeMs = 1000L,
        posX = 0.25f,
        scaleX = 1.5f,
        scaleY = 1.5f,
        rotation = 90f,
        opacity = 0.5f,
        interpolation = KeyframeInterpolation.EASE_IN_OUT,
        customCurvePoints = listOf(0.25f, 0.1f, 0.75f, 0.9f)
      )
    ),
    speedCurve = SpeedCurve(
      preset = SpeedCurvePreset.BULLET_TIME,
      bezierPoints = listOf(0.4f, 0.0f, 0.6f, 1.0f),
      velocityGraph = listOf(SpeedPoint(x = 0.0f, y = 0.5f), SpeedPoint(x = 1.0f, y = 0.5f))
    ),
    mask = MaskSettings(enabled = true, shape = MaskShape.CIRCLE, posX = 0.1f, width = 0.5f, height = 0.5f, feather = 0.2f),
    trackIndex = 0
  )

  /** The model the historical JSON must decode to (missing fields fall back to Kotlin defaults). */
  private fun expectedHistoricalTimeline() = Timeline(
    videoClips = listOf(historicalVideoClip()),
    audioClips = listOf(
      AudioClip(
        id = "ac1",
        uri = "file:///audio/bed.mp3",
        title = "Bed",
        timelineStartMs = 500L,
        durationMs = 3000L,
        sourceEndMs = 3000L,
        volume = 0.5f,
        fadeInMs = 200L,
        fadeOutMs = 300L,
        waveformData = listOf(0.1f, 0.5f, 0.9f),
        gainDb = -3.5f,
        trackIndex = 1,
        audioEffects = AudioEffectsSettings(
          noiseReductionDb = 6.0f,
          voiceEffect = VoiceEffect.DEEP_VOICE,
          pitchShiftSemitones = -2.0f,
          normalizeVolume = true
        )
      )
    ),
    textClips = listOf(
      TextClip(
        id = "tx1",
        text = "Hello World",
        timelineStartMs = 1000L,
        durationMs = 2000L,
        fontSizeSp = 32.0f,
        textColor = 0xFFFFFFFF,
        posY = 0.5f,
        words = listOf(WordTiming(word = "Hello", startMs = 1000L, durationMs = 500L))
      )
    ),
    stickerClips = listOf(
      StickerClip(
        id = "st1",
        emojiOrAsset = "🔥",
        timelineStartMs = 2000L,
        durationMs = 1500L,
        posX = -0.2f,
        scale = 1.8f,
        animationType = StickerAnimationType.BOUNCE,
        trackIndex = 2
      )
    ),
    effectClips = listOf(
      EffectClip(id = "ef1", effectType = EffectType.GLOW, timelineStartMs = 500L, durationMs = 1000L, intensity = 0.6f, trackIndex = 3)
    ),
    shapeClips = listOf(
      ShapeClip(id = "sh1", shapeType = MaskShape.STAR, timelineStartMs = 0L, durationMs = 2500L, width = 320f, height = 240f, rotation = 45f, trackIndex = 1)
    ),
    compoundClips = listOf(
      CompoundClip(
        id = "cc1",
        name = "Intro Group",
        nested = Timeline(
          videoClips = listOf(
            VideoClip(
              id = "nested1",
              uri = "compound://cc1",
              name = "Nested",
              durationMs = 1500L,
              sourceEndMs = 1500L,
              mimeType = "application/x-compound-clip"
            )
          )
        ),
        contentDurationMs = 1500L
      )
    ),
    transitions = listOf(Transition(id = "tr1", clipIndexBefore = 0, type = TransitionType.FADE, durationMs = 500L)),
    adjustments = VideoAdjustments(brightness = 0.1f, saturation = 1.2f),
    filter = FilterSettings(type = FilterType.NONE, intensity = 0.8f, enabled = true),
    canvasBackgroundColor = 0xFF000000,
    aspectRatio = AspectRatio.RATIO_16_9,
    trackSettings = mapOf(
      TrackType.MAIN_VIDEO to TrackSettings(type = TrackType.MAIN_VIDEO, isLocked = true, height = TrackHeight.COMPACT),
      TrackType.AUDIO to TrackSettings(type = TrackType.AUDIO, isMuted = true)
    ),
    markers = listOf(TimelineMarker(id = "mk1", timeMs = 1200L, label = "drop", type = MarkerType.BEAT, color = 0xFFFFD700)),
    version = 1,
    captionSpeakers = listOf(TimelineSpeaker(id = "sp1", label = "Speaker 1")),
    audioLaneRoles = listOf(AudioLaneRole(trackIndex = 1, role = AudioTrackRole.MUSIC)),
    audioDucking = listOf(AudioDuckingSettings(targetTrackIndex = 1)),
    visualLayerOrder = listOf("vc1", "tx1")
  )

  /**
   * Representative full-featured timeline (video/overlay/audio/text/sticker/effect/shape clips,
   * compound nest, keyframes, speed curves, mask, chroma key, crop, track settings, custom NLE
   * tracks, markers, ducking, lane roles, speakers, layer order) - the autosave's write/read
   * contract: parsed-equality round trip plus byte-stable re-serialization.
   */
  private fun representativeTimeline(): Timeline {
    val videoClip = VideoClip(
      id = "vc1",
      uri = "file:///videos/a.mp4",
      name = "Intro",
      timelineStartMs = 0L,
      durationMs = 4000L,
      sourceStartMs = 500L,
      sourceEndMs = 4500L,
      speed = 1.5f,
      volume = 0.8f,
      opacity = 0.9f,
      width = 1280,
      height = 720,
      keyframes = listOf(
        ClipKeyframe(id = "kf1", timeMs = 250L, posX = 0.1f, posY = -0.2f, scaleX = 1.2f, scaleY = 1.2f, rotation = 12f, volume = 0.9f),
        ClipKeyframe(id = "kf2", timeMs = 3750L, posX = -0.1f, posY = 0.2f, scaleX = 0.9f, scaleY = 0.9f, rotation = -8f)
      ),
      filter = FilterSettings(type = FilterType.GLOW, intensity = 0.7f),
      adjustments = VideoAdjustments(brightness = 0.05f, contrast = 1.1f, temperature = -0.2f),
      mask = MaskSettings(enabled = true, shape = MaskShape.LINEAR, rotation = 15f, feather = 0.25f),
      speedCurve = SpeedCurve(
        preset = SpeedCurvePreset.HERO_MONTAGE,
        bezierPoints = listOf(0.3f, 0.0f, 0.7f, 1.0f),
        velocityGraph = listOf(SpeedPoint(x = 0.0f, y = 0.4f), SpeedPoint(x = 1.0f, y = 1.6f))
      ),
      audioEffects = AudioEffectsSettings(noiseReductionDb = 4.0f, pitchShiftSemitones = 1.5f),
      trackIndex = 0,
      chromaKey = ChromaKeySettings(enabled = true),
      crop = CropSettings(
        left = 0.1f,
        top = 0.05f,
        right = 0.1f,
        bottom = 0.05f,
        rotationDegrees = 2.5f,
        presetId = "16_9",
        canvasMode = CropCanvasMode.FILL
      )
    )
    val overlayClip = VideoClip(
      id = "ov1",
      uri = "file:///videos/overlay.mp4",
      name = "Overlay",
      timelineStartMs = 2000L,
      durationMs = 2000L,
      sourceEndMs = 2000L,
      opacity = 0.75f,
      blendMode = "Screen",
      trackIndex = 1
    )
    val audioClip = AudioClip(
      id = "ac1",
      uri = "file:///audio/bed.mp3",
      title = "Bed",
      timelineStartMs = 500L,
      durationMs = 3000L,
      sourceEndMs = 3000L,
      volume = 0.5f,
      fadeInMs = 200L,
      fadeOutMs = 300L,
      waveformData = listOf(0.1f, 0.5f, 0.9f),
      gainDb = -3.5f,
      trackIndex = 1,
      audioEffects = AudioEffectsSettings(noiseReductionDb = 6.0f, voiceEffect = VoiceEffect.DEEP_VOICE)
    )
    return Timeline(
      videoClips = listOf(videoClip),
      overlayClips = listOf(overlayClip),
      audioClips = listOf(audioClip),
      textClips = listOf(
        TextClip(
          id = "tx1",
          text = "Hello World",
          timelineStartMs = 1000L,
          durationMs = 2000L,
          fontSizeSp = 32.0f,
          textColor = 0xFFFFFFFF,
          posY = 0.5f,
          animationIn = "Fade In",
          words = listOf(WordTiming(word = "Hello", startMs = 1000L, durationMs = 500L))
        )
      ),
      stickerClips = listOf(
        StickerClip(id = "st1", emojiOrAsset = "🔥", timelineStartMs = 2000L, durationMs = 1500L, posX = -0.2f, scale = 1.8f, animationType = StickerAnimationType.BOUNCE, trackIndex = 2)
      ),
      effectClips = listOf(
        EffectClip(id = "ef1", effectType = EffectType.GLOW, timelineStartMs = 500L, durationMs = 1000L, intensity = 0.6f, trackIndex = 3)
      ),
      shapeClips = listOf(
        ShapeClip(id = "sh1", shapeType = MaskShape.STAR, timelineStartMs = 0L, durationMs = 2500L, width = 320f, height = 240f, rotation = 45f, trackIndex = 1)
      ),
      compoundClips = listOf(
        CompoundClip(
          id = "cc1",
          name = "Intro Group",
          nested = Timeline(videoClips = listOf(VideoClip(id = "nested1", uri = "compound://cc1", name = "Nested", durationMs = 1500L, sourceEndMs = 1500L, mimeType = "application/x-compound-clip"))),
          contentDurationMs = 1500L
        )
      ),
      transitions = listOf(Transition(id = "tr1", clipIndexBefore = 0, type = TransitionType.FADE, durationMs = 500L)),
      adjustments = VideoAdjustments(brightness = 0.1f, saturation = 1.2f),
      filter = FilterSettings(type = FilterType.NONE, intensity = 0.8f, enabled = true),
      aspectRatio = AspectRatio.RATIO_16_9,
      tracks = listOf(
        NleTrack(
          trackId = "track_main_video",
          trackType = TrackType.MAIN_VIDEO,
          displayName = "Main Video",
          order = 0,
          zOrder = 0,
          metadata = mapOf("origin" to "synthesized")
        )
      ),
      markers = listOf(TimelineMarker(id = "mk1", timeMs = 1200L, label = "drop", type = MarkerType.BEAT, color = 0xFFFFD700)),
      version = 1,
      captionSpeakers = listOf(TimelineSpeaker(id = "sp1", label = "Speaker 1")),
      audioLaneRoles = listOf(AudioLaneRole(trackIndex = 1, role = AudioTrackRole.MUSIC)),
      audioDucking = listOf(AudioDuckingSettings(targetTrackIndex = 1)),
      visualLayerOrder = listOf("vc1", "ov1", "tx1")
    )
  }

  @Test
  fun golden_representativeTimeline_roundTripsThroughCurrentStack() {
    val timeline = representativeTimeline()
    val json = TimelineSerializer.serializeTimeline(timeline)
    // Canonical format fragments: property names + enum-name encoding must not drift.
    assertTrue(json.contains("\"name\":\"Intro\""))
    assertTrue(json.contains("\"aspectRatio\":\"RATIO_16_9\""))
    assertTrue(json.contains("\"preset\":\"HERO_MONTAGE\""))
    val restored = TimelineSerializer.fromJsonOrNull(json)
    assertNotNull(restored)
    assertEquals(timeline, restored)
    // Byte-level writer determinism: the same model always serializes to the same document.
    assertEquals(json, TimelineSerializer.serializeTimeline(restored!!))
  }

  @Test
  fun golden_projectPackage_roundTripsTimelineAndSettings() {
    val timeline = representativeTimeline()
    val settings = ProjectSettings(
      aspectRatio = AspectRatio.RATIO_16_9,
      resolution = Resolution.RES_4K,
      fps = FrameRate.FPS_60,
      playheadMs = 1200L
    )
    val pkg = TimelineSerializer.buildProjectPackage(
      projectId = "proj1",
      projectName = "Golden",
      settings = settings,
      timeline = timeline,
      isDraft = false
    )
    val json = TimelineSerializer.toPackageJson(pkg)
    val restored = TimelineSerializer.fromPackageJson(json)
    assertNotNull(restored)
    assertEquals("proj1", restored!!.projectId)
    assertEquals(timeline, restored.timeline)
    assertEquals(Resolution.RES_4K, restored.settings.resolution)
    assertEquals(FrameRate.FPS_60, restored.settings.fps)
    assertEquals(1200L, restored.settings.playheadMs)
    assertEquals(false, restored.isDraft)
  }

  @Test
  fun historicalTimelineJson_parsesToExpectedModel() {
    val restored = TimelineSerializer.fromJsonOrNull(historicalTimelineJson)
    assertNotNull("historical autosave JSON must stay readable", restored)
    assertEquals(expectedHistoricalTimeline(), restored)
  }

  @Test
  fun historicalTimelineJson_roundTripsThroughCurrentWriter_withoutLoss() {
    val firstPass = TimelineSerializer.fromJsonOrNull(historicalTimelineJson)
    assertNotNull(firstPass)
    // The current stack must be able to re-write historical data losslessly: parse -> serialize
    // -> parse again yields the identical model (the compat contract for consolidation work).
    val rewritten = TimelineSerializer.serializeTimeline(firstPass!!)
    val secondPass = TimelineSerializer.fromJsonOrNull(rewritten)
    assertEquals(expectedHistoricalTimeline(), secondPass)
    assertEquals(firstPass, secondPass)
    assertTrue(rewritten.contains("\"preset\":\"BULLET_TIME\""))
    assertTrue(rewritten.contains("\"emojiOrAsset\":\"🔥\""))
  }

  @Test
  fun historicalV2PackageWrapperJson_unwrapsInnerTimeline() {
    val json = """
      {"version":2,"projectId":"p1","projectName":"Legacy Save","settings":{},
       "mediaReferences":[],
       "timeline":{"videoClips":[{"id":"c1","uri":"file:///a.mp4","name":"A"}]}}
    """.trimIndent()
    val restored = TimelineSerializer.fromJsonOrNull(json)
    assertNotNull(restored)
    assertEquals(
      Timeline(videoClips = listOf(VideoClip(id = "c1", uri = "file:///a.mp4", name = "A"))),
      restored
    )
  }
}
