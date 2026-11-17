package com.example

import com.example.domain.model.ClipAnimationSettings
import com.example.domain.model.ClipKeyframe
import com.example.domain.model.ComboAnimationType
import com.example.domain.model.InAnimationType
import com.example.domain.model.OutAnimationType
import com.example.domain.model.StickerAnimationType
import com.example.domain.model.StickerClip
import com.example.domain.model.TextClip
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.KeyframeInterpolator
import com.example.engine.SelectedTrackElement
import com.example.engine.TimelineEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression tests for the Animation Engine integration fix:
 *  1. selecting ANY normal preset stores the real preset (never silently falls back to None);
 *  2. the selection round-trips through getClipAnimationSettings for every object type;
 *  3. IN and OUT animations are independent;
 *  4. the shared evaluator (KeyframeInterpolator) produces the actual preset motion for
 *     video, text and sticker clips alike (preview == export code path);
 *  5. legacy clips (string fields / baked keyframes) keep animating unchanged.
 */
class AnimationPresetIntegrationTest {

  private lateinit var engine: TimelineEngine

  @Before
  fun setUp() {
    engine = TimelineEngine()
    engine.loadTimeline(
      Timeline(
        videoClips = listOf(
          VideoClip(id = "vid1", name = "main", timelineStartMs = 0L, durationMs = 4000L)
        ),
        textClips = listOf(
          TextClip(id = "txt1", text = "Hello", timelineStartMs = 0L, durationMs = 4000L)
        ),
        stickerClips = listOf(
          StickerClip(id = "stk1", emojiOrAsset = "X", timelineStartMs = 0L, durationMs = 4000L)
        )
      )
    )
  }

  // ---------------------------------------------------------------------------------
  // 1. Preset selection stores the actual preset for EVERY object type
  // ---------------------------------------------------------------------------------

  @Test
  fun everyInPreset_roundTrips_onSticker_withoutFallingBackToNone() {
    engine.selectElement(SelectedTrackElement.Sticker("stk1"))
    val presets = InAnimationType.values().filter { it != InAnimationType.NONE }
    for (preset in presets) {
      engine.setClipInAnimation("stk1", preset)
      val settings = engine.getClipAnimationSettings("stk1")
      assertEquals("In preset $preset must persist on a sticker", preset, settings.inType)
    }
  }

  @Test
  fun everyOutPreset_roundTrips_onSticker_withoutFallingBackToNone() {
    engine.selectElement(SelectedTrackElement.Sticker("stk1"))
    val presets = OutAnimationType.values().filter { it != OutAnimationType.NONE }
    for (preset in presets) {
      engine.setClipOutAnimation("stk1", preset)
      val settings = engine.getClipAnimationSettings("stk1")
      assertEquals("Out preset $preset must persist on a sticker", preset, settings.outType)
    }
  }

  @Test
  fun everyComboPreset_roundTrips_onText_withoutFallingBackToNone() {
    engine.selectElement(SelectedTrackElement.Text("txt1"))
    val presets = ComboAnimationType.values().filter { it != ComboAnimationType.NONE }
    for (preset in presets) {
      engine.setClipComboAnimation("txt1", preset)
      val settings = engine.getClipAnimationSettings("txt1")
      assertEquals("Combo preset $preset must persist on a text clip", preset, settings.comboType)
    }
  }

  @Test
  fun everyInPreset_roundTrips_onText_and_onVideo() {
    for (clipId in listOf("txt1", "vid1")) {
      engine.selectElement(
        if (clipId == "txt1") SelectedTrackElement.Text("txt1") else SelectedTrackElement.Video("vid1")
      )
      for (preset in InAnimationType.values().filter { it != InAnimationType.NONE }) {
        engine.setClipInAnimation(clipId, preset)
        assertEquals("In preset $preset must persist on $clipId", preset, engine.getClipAnimationSettings(clipId).inType)
      }
    }
  }

  // ---------------------------------------------------------------------------------
  // 2. IN and OUT are independent
  // ---------------------------------------------------------------------------------

  @Test
  fun inAndOut_areIndependent_onEveryObjectType() {
    for (clipId in listOf("vid1", "txt1", "stk1")) {
      engine.setClipInAnimation(clipId, InAnimationType.SLIDE_LEFT)
      engine.setClipOutAnimation(clipId, OutAnimationType.FADE_OUT)
      val s = engine.getClipAnimationSettings(clipId)
      assertEquals(InAnimationType.SLIDE_LEFT, s.inType)
      assertEquals(OutAnimationType.FADE_OUT, s.outType)
      // changing OUT must not touch IN
      engine.setClipOutAnimation(clipId, OutAnimationType.SPIN_OUT)
      val s2 = engine.getClipAnimationSettings(clipId)
      assertEquals("IN must survive an OUT change on $clipId", InAnimationType.SLIDE_LEFT, s2.inType)
      assertEquals(OutAnimationType.SPIN_OUT, s2.outType)
    }
  }

  @Test
  fun none_isSelectedOnlyWhenExplicitlyChosen() {
    engine.setClipInAnimation("stk1", InAnimationType.BOUNCE_IN)
    assertEquals(InAnimationType.BOUNCE_IN, engine.getClipAnimationSettings("stk1").inType)
    // explicit reset -> None
    engine.setClipInAnimation("stk1", InAnimationType.NONE)
    assertEquals(InAnimationType.NONE, engine.getClipAnimationSettings("stk1").inType)
  }

  // ---------------------------------------------------------------------------------
  // 3. The shared evaluator produces the real preset motion on every object type
  // ---------------------------------------------------------------------------------

  @Test
  fun sharedEvaluator_slideInLeft_movesObjectFromLeft_forStickerTextAndVideo() {
    val presets = listOf(
      VideoClip(id = "v", name = "v", timelineStartMs = 0L, durationMs = 2000L)
        .copy(animation = ClipAnimationSettings(inType = InAnimationType.SLIDE_LEFT, inDurationMs = 1000L)),
      TextClip(id = "t", text = "x", timelineStartMs = 0L, durationMs = 2000L)
        .copy(animation = ClipAnimationSettings(inType = InAnimationType.SLIDE_LEFT, inDurationMs = 1000L)),
      StickerClip(id = "s", emojiOrAsset = "X", timelineStartMs = 0L, durationMs = 2000L)
        .copy(animation = ClipAnimationSettings(inType = InAnimationType.SLIDE_LEFT, inDurationMs = 1000L))
    )
    for (clip in presets) {
      val atStart = when (clip) {
        is VideoClip -> KeyframeInterpolator.interpolate(clip, 0L)
        is TextClip -> KeyframeInterpolator.interpolate(clip, 0L)
        is StickerClip -> KeyframeInterpolator.interpolate(clip, 0L)
        else -> error("unreachable")
      }
      val atEnd = when (clip) {
        is VideoClip -> KeyframeInterpolator.interpolate(clip, 1500L)
        is TextClip -> KeyframeInterpolator.interpolate(clip, 1500L)
        is StickerClip -> KeyframeInterpolator.interpolate(clip, 1500L)
        else -> error("unreachable")
      }
      // "Left" animation: object starts displaced toward the LEFT (negative X) and settles.
      assertTrue("slide-in-left must start left of rest for ${clip.javaClass.simpleName}", atStart.posX < -0.3f)
      assertTrue("slide-in-left must settle at rest for ${clip.javaClass.simpleName}", atEnd.posX > -0.01f)
      // and it must fade in
      assertTrue(atEnd.opacity > 0.95f)
    }
  }

  @Test
  fun sharedEvaluator_directionCorrect_forAllSlideDirections() {
    val duration = 1000L
    fun stickerWith(inType: InAnimationType): StickerClip =
      StickerClip(id = "s", emojiOrAsset = "X", timelineStartMs = 0L, durationMs = 4000L)
        .copy(animation = ClipAnimationSettings(inType = inType, inDurationMs = duration))

    val up = KeyframeInterpolator.interpolate(stickerWith(InAnimationType.SLIDE_UP), 0L)
    val down = KeyframeInterpolator.interpolate(stickerWith(InAnimationType.SLIDE_DOWN), 0L)
    val left = KeyframeInterpolator.interpolate(stickerWith(InAnimationType.SLIDE_LEFT), 0L)
    val right = KeyframeInterpolator.interpolate(stickerWith(InAnimationType.SLIDE_RIGHT), 0L)
    // Edge semantics (spec: "Left animations move from/to the left..."). Engine space: +Y points
    // DOWN (screen position = center + posY * extent/2), so the top edge is negative Y.
    assertTrue("SLIDE_UP starts at the top edge", up.posY < -0.3f)
    assertTrue("SLIDE_DOWN starts at the bottom edge", down.posY > 0.3f)
    assertTrue("SLIDE_LEFT starts at the left edge", left.posX < -0.3f)
    assertTrue("SLIDE_RIGHT starts at the right edge", right.posX > 0.3f)
  }

  @Test
  fun sharedEvaluator_fadeInOut_andZoomChangeScaleAndOpacity() {
    val fadeSticker = StickerClip(id = "s", emojiOrAsset = "X", timelineStartMs = 0L, durationMs = 4000L)
      .copy(
        animation = ClipAnimationSettings(
          inType = InAnimationType.FADE_IN, inDurationMs = 1000L,
          outType = OutAnimationType.FADE_OUT, outDurationMs = 1000L
        )
      )
    val mid = KeyframeInterpolator.interpolate(fadeSticker, 2000L)
    assertEquals("mid-clip opacity is the base opacity", 1f, mid.opacity, 0.02f)
    val atStart = KeyframeInterpolator.interpolate(fadeSticker, 0L)
    assertTrue("entrance starts transparent", atStart.opacity < 0.2f)
    val atEnd = KeyframeInterpolator.interpolate(fadeSticker, 3950L)
    assertTrue("exit ends transparent", atEnd.opacity < 0.2f)

    val zoom = StickerClip(id = "z", emojiOrAsset = "X", timelineStartMs = 0L, durationMs = 4000L)
      .copy(animation = ClipAnimationSettings(inType = InAnimationType.ZOOM_IN, inDurationMs = 1000L))
    assertTrue("zoom-in grows", KeyframeInterpolator.interpolate(zoom, 950L).scale >
      KeyframeInterpolator.interpolate(zoom, 100L).scale)
  }

  @Test
  fun sharedEvaluator_loopPresets_actuallyMoveTheObject() {
    val floatSticker = StickerClip(id = "s", emojiOrAsset = "X", timelineStartMs = 0L, durationMs = 10000L)
      .copy(animation = ClipAnimationSettings(comboType = ComboAnimationType.FLOATING))
    val a = KeyframeInterpolator.interpolate(floatSticker, 0L)
    val b = KeyframeInterpolator.interpolate(floatSticker, 700L)
    assertNotEquals("FLOATING must move the sticker over time", a.posY, b.posY, 1e-4f)

    val spinText = TextClip(id = "t", text = "x", timelineStartMs = 0L, durationMs = 10000L)
      .copy(animation = ClipAnimationSettings(comboType = ComboAnimationType.CONTINUOUS_ROTATE))
    val r0 = KeyframeInterpolator.interpolate(spinText, 0L)
    val r1 = KeyframeInterpolator.interpolate(spinText, 1500L)
    assertNotEquals("CONTINUOUS_ROTATE must rotate the text over time", r0.rotation, r1.rotation, 1e-3f)
  }

  // ---------------------------------------------------------------------------------
  // 4. 3D presets produce real 3D transform state through the same evaluator
  // ---------------------------------------------------------------------------------

  @Test
  fun threeD_normalPreset_producesPerspectiveState() {
    val clip = TextClip(id = "t", text = "x", timelineStartMs = 0L, durationMs = 4000L)
      .copy(animation = ClipAnimationSettings(inType = InAnimationType.FLIP_3D_IN, inDurationMs = 1000L))
    val mid = KeyframeInterpolator.interpolate(clip, 300L)
    assertTrue("3D flip-in must rotate around Y", Math.abs(mid.rotationY) > 10f)
    assertTrue("3D flip-in must enable the perspective camera", mid.perspective > 0f)
    assertTrue(mid.has3D)
  }

  // ---------------------------------------------------------------------------------
  // 5. Motion path keyframes drive the object; base video without keyframes stays still
  // ---------------------------------------------------------------------------------

  @Test
  fun motionPath_keyframes_moveTheSelectedObjectOnly() {
    val pathKfs = listOf(
      ClipKeyframe(timeMs = 0L, posX = -0.6f, posY = 0.0f),
      ClipKeyframe(timeMs = 500L, posX = 0.0f, posY = 0.4f),
      ClipKeyframe(timeMs = 1000L, posX = 0.6f, posY = 0.0f)
    )
    val movingSticker = StickerClip(
      id = "moving", emojiOrAsset = "X", timelineStartMs = 0L, durationMs = 4000L, keyframes = pathKfs
    )
    val stillSticker = StickerClip(id = "still", emojiOrAsset = "X", timelineStartMs = 0L, durationMs = 4000L)

    val p0 = KeyframeInterpolator.interpolate(movingSticker, 0L)
    val p250 = KeyframeInterpolator.interpolate(movingSticker, 250L)
    val p1000 = KeyframeInterpolator.interpolate(movingSticker, 1000L)
    assertTrue(p0.posX < p250.posX)
    assertTrue(p250.posX < p1000.posX)
    assertEquals("object rests at the path end", 0.6f, p1000.posX, 0.01f)

    val still0 = KeyframeInterpolator.interpolate(stillSticker, 0L)
    val still900 = KeyframeInterpolator.interpolate(stillSticker, 900L)
    assertEquals("unselected clips must not move", still0.posX, still900.posX, 1e-6f)
    assertEquals("unselected clips must not move", still0.posY, still900.posY, 1e-6f)
  }

  // ---------------------------------------------------------------------------------
  // 6. Legacy compatibility
  // ---------------------------------------------------------------------------------

  @Test
  fun legacyTextClip_withStringAnimation_stillResolvesAndAnimates() {
    // Old project: entrance stored as a display-name string, animation block absent.
    val legacy = TextClip(
      id = "old", text = "x", timelineStartMs = 0L, durationMs = 4000L,
      animationIn = "Fade In", animDurationMs = 600L
    )
    engine.loadTimeline(engine.timeline.value.copy(textClips = listOf(legacy)))
    assertEquals(InAnimationType.FADE_IN, engine.getClipAnimationSettings("old").inType)

    // Selecting a new preset migrates the clip to the settings block and keeps it selected.
    engine.setClipInAnimation("old", InAnimationType.ZOOM_IN)
    val s = engine.getClipAnimationSettings("old")
    assertEquals(InAnimationType.ZOOM_IN, s.inType)
    assertEquals(InAnimationType.ZOOM_IN, legacyAnimationOf("old").inType)
  }

  @Test
  fun legacyStickerLoop_stillApplies_withoutSettingsBlock() {
    val legacy = StickerClip(
      id = "old_stk", emojiOrAsset = "X", timelineStartMs = 0L, durationMs = 4000L,
      animationType = StickerAnimationType.PULSE
    )
    // The legacy sticker loop lives in StickerLayerRenderer (drives preview AND the export graph).
    val a = com.example.engine.composition.StickerLayerRenderer.evaluateAnimation(legacy, 0L).scale
    val b = com.example.engine.composition.StickerLayerRenderer.evaluateAnimation(legacy, 196L).scale
    assertNotEquals("legacy sticker loop must still animate", a, b, 1e-4f)
    // With an explicit settings block the shared evaluator owns the motion instead (no double).
    val settingsDriven = legacy.copy(
      animation = ClipAnimationSettings(comboType = ComboAnimationType.SMOOTH_PULSE)
    )
    val c = com.example.engine.composition.StickerLayerRenderer.evaluateAnimation(settingsDriven, 0L)
    val d = com.example.engine.composition.StickerLayerRenderer.evaluateAnimation(settingsDriven, 625L)
    assertNotEquals("settings-driven loop must animate through the shared evaluator", c.scale, d.scale, 1e-4f)
  }

  @Test
  fun stickerPanelLegacyPick_syncsWithSettingsBlock() {
    engine.updateStickerAnimation("stk1", StickerAnimationType.HEARTBEAT)
    val s = engine.getClipAnimationSettings("stk1")
    assertEquals(ComboAnimationType.HEARTBEAT, s.comboType)
    // and the round trip back into the panel chip stays consistent
    assertEquals(
      StickerAnimationType.HEARTBEAT,
      engine.timeline.value.stickerClips.find { it.id == "stk1" }?.animationType
    )
  }

  // ---------------------------------------------------------------------------------
  // 7. Duration slider changes the real timing
  // ---------------------------------------------------------------------------------

  @Test
  fun durationSlider_changesTheRealAnimationTiming() {
    engine.setClipInAnimation("stk1", InAnimationType.SLIDE_LEFT)
    engine.updateClipAnimation("stk1") { it.copy(inDurationMs = 2000L) }
    val clip = engine.timeline.value.stickerClips.find { it.id == "stk1" }!!
    // With a 2000 ms entrance, the object is still clearly left of rest at t=1000.
    val mid = KeyframeInterpolator.interpolate(clip, 1000L)
    assertTrue("longer duration must stretch the motion", mid.posX < -0.05f)
    assertEquals(2000L, engine.getClipAnimationSettings("stk1").inDurationMs)
  }

  // ---------------------------------------------------------------------------------
  // helpers
  // ---------------------------------------------------------------------------------

  private fun legacyAnimationOf(clipId: String): ClipAnimationSettings =
    engine.timeline.value.textClips.find { it.id == clipId }?.animation
      ?: error("text clip missing")
}
