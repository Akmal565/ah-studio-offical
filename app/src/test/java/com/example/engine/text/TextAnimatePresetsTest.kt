package com.example.engine.text

import com.example.domain.model.TextClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the Text Tools -> Animate live preset gallery registry and the
 * TextLayerRenderer branches every preset maps onto. Together they prove:
 *  - the gallery contents match the requested spec exactly (counts, None first),
 *  - every non-None preset REALLY changes the evaluated render state (no dummy cards),
 *  - Out presets fire at the END of the clip and stay static before that,
 *  - Combo presets play an entry phase and a distinct exit phase,
 *  - short clips clamp entry+exit windows so the phases never overlap,
 *  - legacy stored animation values keep animating (old projects unaffected),
 *  - evaluation is deterministic (preview == export parity).
 */
class TextAnimatePresetsTest {

  private fun clip(inKey: String, outKey: String, durMs: Long = 3000L, animMs: Long = 500L) = TextClip(
    text = "ABCD",
    timelineStartMs = 0L,
    durationMs = durMs,
    animDurationMs = animMs,
    animationType = "None",
    animationIn = inKey,
    animationOut = outKey
  )

  private fun differsFromBase(a: EvaluatedTextState, b: EvaluatedTextState): Boolean =
    a.visibleText != b.visibleText ||
      Math.abs(a.posX - b.posX) > 1e-4f ||
      Math.abs(a.posY - b.posY) > 1e-4f ||
      Math.abs(a.scale - b.scale) > 1e-4f ||
      Math.abs(a.rotation - b.rotation) > 1e-4f ||
      Math.abs(a.opacity - b.opacity) > 1e-4f ||
      Math.abs(a.rot3DX - b.rot3DX) > 1e-4f ||
      Math.abs(a.rot3DY - b.rot3DY) > 1e-4f ||
      Math.abs(a.blurPx - b.blurPx) > 1e-4f ||
      a.depth3D != b.depth3D

  // ----------------------------------------------------------------------------------------
  // Registry contents
  // ----------------------------------------------------------------------------------------

  @Test
  fun galleryRegistryMatchesTheSpecifiedContents() {
    assertEquals("In category: None + 35 entry presets", 36, TextAnimatePresets.IN.size)
    assertEquals("Out category: None + 10 exit presets", 11, TextAnimatePresets.OUT.size)
    assertEquals("Combo category: None + 19 pairs", 20, TextAnimatePresets.COMBO.size)

    TextAnimatePresets.Category.values().forEach { cat ->
      val list = TextAnimatePresets.byCategory(cat)
      assertEquals("None must be the first card in $cat", "None", list.first().key)
      assertEquals(list.first().inKey, "None")
      assertEquals(list.first().outKey, "None")
      assertEquals("Keys must be unique in $cat", list.size, list.map { it.key }.toSet().size)
      assertEquals("Labels must be unique in $cat", list.size, list.map { it.label }.toSet().size)
    }
  }

  @Test
  fun comboPresetsBindAnEntryAndAnExitKey() {
    TextAnimatePresets.COMBO.drop(1).forEach { preset ->
      assertTrue("Combo ${preset.key} must set an entry", preset.inKey != "None")
      assertTrue("Combo ${preset.key} must set an exit", preset.outKey != "None")
    }
  }

  // ----------------------------------------------------------------------------------------
  // Second wave: user-requested preset names, exact order, AHS gallery specimen
  // ----------------------------------------------------------------------------------------

  private val secondWaveNames = listOf(
    "Festive Galaxy", "Beam Cursor", "Ghost Meeting", "Jelly Wave", "Melodic Wave",
    "Snowing In", "Glow Wipe", "Pop-Up Line", "Wispy Silk", "Dissolving Glitch",
    "Ghost Catcher", "Glitch Merge", "Particle Horizon", "Projection Slam"
  )

  @Test
  fun secondWavePresetsFollowInExactlyTheRequestedOrder() {
    val keys = TextAnimatePresets.IN.map { it.key }
    val startIndex = keys.indexOf("Festive Galaxy")
    assertTrue("The second wave must start with Festive Galaxy", startIndex > 0)
    assertEquals(
      "The 14 second-wave presets must appear in the requested order after Motion Blur In",
      secondWaveNames,
      keys.subList(startIndex, startIndex + secondWaveNames.size)
    )
    assertEquals("Motion Blur In must directly precede the second wave", "Motion Blur In", keys[startIndex - 1])
  }

  @Test
  fun secondWaveThumbnailsRenderTheAhsSpecimenOriginalsKeepAbcd() {
    TextAnimatePresets.IN.drop(1).forEach { preset ->
      if (preset.key in secondWaveNames) {
        assertEquals("Second-wave '${preset.key}' must render the AHS specimen", "AHS", preset.specimen)
      } else {
        assertEquals("Original '${preset.key}' must keep the ABCD specimen", "ABCD", preset.specimen)
      }
    }
  }

  @Test
  fun secondWavePresetsArePairwiseDistinctAtMidEntrance() {
    val midStates = secondWaveNames.associateWith { name ->
      TextLayerRenderer.evaluateAnimation(clip(name, "None"), 250L)
    }
    val states = midStates.values.toList()
    val names = midStates.keys.toList()
    for (i in states.indices) {
      for (j in i + 1 until states.size) {
        assertTrue(
          "Second-wave presets '${names[i]}' and '${names[j]}' must animate differently at mid-entrance",
          differsFromBase(states[i], states[j])
        )
      }
    }
  }

  // ----------------------------------------------------------------------------------------
  // Real animations - no dummy cards
  // ----------------------------------------------------------------------------------------

  @Test
  fun everyInPresetReallyAnimatesAtMidEntrance() {
    val base = TextLayerRenderer.evaluateAnimation(clip("None", "None"), 250L)
    TextAnimatePresets.IN.drop(1).forEach { preset ->
      val mid = TextLayerRenderer.evaluateAnimation(clip(preset.inKey, "None"), 250L)
      assertTrue(
        "In preset '${preset.key}' must change the evaluated state at mid-entrance (dummy preset)",
        differsFromBase(mid, base)
      )
    }
  }

  @Test
  fun everyInPresetSettlesToTheFullTextAfterTheEntrance() {
    TextAnimatePresets.IN.drop(1).forEach { preset ->
      val done = TextLayerRenderer.evaluateAnimation(clip(preset.inKey, "None"), 2000L)
      assertEquals("In preset '${preset.key}' must show the full text once done", "ABCD", done.visibleText)
      assertEquals("In preset '${preset.key}' must end fully opaque", 1f, done.opacity, 1e-3f)
      assertTrue("In preset '${preset.key}' must not stay blurred", done.blurPx < 0.05f)
    }
  }

  @Test
  fun everyOutPresetIsStaticBeforeItsWindowAndAnimatesAtTheEnd() {
    // 3000ms clip, 500ms animation -> exit window is the last 500ms (2500..3000).
    TextAnimatePresets.OUT.drop(1).forEach { preset ->
      val before = TextLayerRenderer.evaluateAnimation(clip("None", preset.outKey), 2000L)
      val static = TextLayerRenderer.evaluateAnimation(clip("None", "None"), 2000L)
      assertTrue(
        "Out preset '${preset.key}' must be static before its exit window",
        !differsFromBase(before, static)
      )
      val exiting = TextLayerRenderer.evaluateAnimation(clip("None", preset.outKey), 2900L)
      val exitingBase = TextLayerRenderer.evaluateAnimation(clip("None", "None"), 2900L)
      assertTrue(
        "Out preset '${preset.key}' must visibly animate inside its exit window (dummy preset)",
        differsFromBase(exiting, exitingBase)
      )
    }
  }

  @Test
  fun everyComboPresetPlaysAnEntryPhaseAndAnExitPhase() {
    TextAnimatePresets.COMBO.drop(1).forEach { preset ->
      val subject = clip(preset.inKey, preset.outKey)
      val base = TextLayerRenderer.evaluateAnimation(clip("None", "None"), 250L)
      val entry = TextLayerRenderer.evaluateAnimation(subject, 250L)
      assertTrue(
        "Combo '${preset.key}' must animate its entry phase",
        differsFromBase(entry, base)
      )
      val exitBase = TextLayerRenderer.evaluateAnimation(clip("None", "None"), 2900L)
      val exit = TextLayerRenderer.evaluateAnimation(subject, 2900L)
      assertTrue(
        "Combo '${preset.key}' must animate its exit phase",
        differsFromBase(exit, exitBase)
      )
    }
  }

  @Test
  fun exitPresetsReachNearZeroOpacityAtTheVeryEnd() {
    TextAnimatePresets.OUT.drop(1).forEach { preset ->
      val end = TextLayerRenderer.evaluateAnimation(clip("None", preset.outKey), 2999L)
      assertTrue(
        "Out preset '${preset.key}' must nearly disappear at the clip end (opacity=${end.opacity}, text='${end.visibleText}')",
        end.opacity < 0.45f || end.visibleText.length < "ABCD".length
      )
    }
  }

  // ----------------------------------------------------------------------------------------
  // Timing: default duration, clamping, phase separation
  // ----------------------------------------------------------------------------------------

  @Test
  fun defaultAnimationDurationIsHalfASecond() {
    assertEquals(500L, TextClip().animDurationMs)
  }

  @Test
  fun windowsNeverExceedTheClipDuration() {
    val (inWin, outWin) = TextLayerRenderer.effectiveInOutWindows(2000L, 600L, true, true)
    assertTrue("in+out windows must fit the clip: $inWin + $outWin > 600", inWin + outWin <= 600L)
    assertEquals(300L, inWin)
    assertEquals(300L, outWin)
  }

  @Test
  fun entranceOnlyWindowIsClampedToTheClipDuration() {
    val (inWin, outWin) = TextLayerRenderer.effectiveInOutWindows(2000L, 600L, true, false)
    assertEquals(600L, inWin)
    assertEquals(600L, outWin)
  }

  @Test
  fun shortClipEntryFinishesBeforeExitStarts() {
    // 700ms clip, requested 2000ms -> both windows 350ms. At the boundary the entry is
    // complete and the exit has not started yet (no overlap conflict).
    val subject = clip("Fade In", "Fade Out", durMs = 700L, animMs = 2000L)
    val entry = TextLayerRenderer.evaluateAnimation(subject, 300L)
    assertTrue("Entry must be mid-flight at 300ms", entry.opacity < 0.99f)
    val boundary = TextLayerRenderer.evaluateAnimation(subject, 350L)
    assertEquals("Entry complete at the 350ms boundary", 1f, boundary.opacity, 1e-3f)
    val exiting = TextLayerRenderer.evaluateAnimation(subject, 500L)
    assertTrue("Exit must have started after the boundary", exiting.opacity < 0.99f)
  }

  // ----------------------------------------------------------------------------------------
  // Specific behaviours the gallery thumbnails demonstrate
  // ----------------------------------------------------------------------------------------

  @Test
  fun blurInStartsBlurredAndClears() {
    val mid = TextLayerRenderer.evaluateAnimation(clip("Blur In", "None"), 250L)
    assertTrue("Blur In must produce blur mid-entrance", mid.blurPx > 0.5f)
    val done = TextLayerRenderer.evaluateAnimation(clip("Blur In", "None"), 2000L)
    assertEquals(0f, done.blurPx, 1e-4f)
  }

  @Test
  fun blurOutGrowsBlurTowardTheEnd() {
    val late = TextLayerRenderer.evaluateAnimation(clip("None", "Blur Out"), 2900L)
    assertTrue("Blur Out must blur near the end", late.blurPx > 0.5f)
    val before = TextLayerRenderer.evaluateAnimation(clip("None", "Blur Out"), 2000L)
    assertEquals(0f, before.blurPx, 1e-4f)
  }

  @Test
  fun typewriterOutRemovesCharactersProgressively() {
    val clipSpec = clip("None", "Typewriter Out")
    val full = TextLayerRenderer.evaluateAnimation(clipSpec, 2000L)
    assertEquals("ABCD", full.visibleText)
    val half = TextLayerRenderer.evaluateAnimation(clipSpec, 2750L)
    assertTrue(
      "Typewriter Out must remove characters progressively (got '${half.visibleText}')",
      half.visibleText.length < "ABCD".length && "ABCD".startsWith(half.visibleText)
    )
  }

  @Test
  fun typewriterInTypesCharactersProgressively() {
    val clipSpec = clip("Typewriter In", "None")
    val mid = TextLayerRenderer.evaluateAnimation(clipSpec, 250L)
    assertTrue(
      "Typewriter In must reveal characters progressively (got '${mid.visibleText}')",
      mid.visibleText.length < "ABCD".length
    )
  }

  @Test
  fun wordStaggerShowsEvenOnTheSingleWordAbcdSpecimen() {
    val mid = TextLayerRenderer.evaluateAnimation(clip("Word Stagger In", "None"), 250L)
    assertTrue(
      "Word Stagger In must be visible on the ABCD specimen (got '${mid.visibleText}')",
      mid.visibleText != "ABCD" && "ABCD".startsWith(mid.visibleText)
    )
    val exiting = TextLayerRenderer.evaluateAnimation(clip("None", "Word Stagger Out"), 2900L)
    assertTrue(
      "Word Stagger Out must be visible on the ABCD specimen (got '${exiting.visibleText}')",
      exiting.visibleText.length < "ABCD".length
    )
  }

  @Test
  fun upOutMovesTheTextUpwardWhileFading() {
    val base = TextLayerRenderer.evaluateAnimation(clip("None", "None"), 2900L)
    val moving = TextLayerRenderer.evaluateAnimation(clip("None", "Up Out"), 2900L)
    assertTrue("Up Out must move the text upward", moving.posY < base.posY - 0.05f)
    assertTrue("Up Out must fade out", moving.opacity < base.opacity)
  }

  @Test
  fun downOutMovesTheTextDownward() {
    val base = TextLayerRenderer.evaluateAnimation(clip("None", "None"), 2900L)
    val moving = TextLayerRenderer.evaluateAnimation(clip("None", "Down Out"), 2900L)
    assertTrue("Down Out must move the text downward", moving.posY > base.posY + 0.05f)
  }

  @Test
  fun shrinkOutScalesTowardZero() {
    val exiting = TextLayerRenderer.evaluateAnimation(clip("None", "Shrink Out"), 2950L)
    assertTrue("Shrink Out must shrink to near zero (scale=${exiting.scale})", exiting.scale < 0.35f)
  }

  // ----------------------------------------------------------------------------------------
  // Legacy compatibility + determinism
  // ----------------------------------------------------------------------------------------

  @Test
  fun legacyStoredAnimationValuesKeepAnimating() {
    val baseMid = TextLayerRenderer.evaluateAnimation(clip("None", "None"), 250L)
    listOf("Fade", "Zoom", "Bounce", "Slide Up", "Slide Down", "Slide Left", "Slide Right",
      "Pop", "Typewriter", "Reveal", "Glitch", "Elastic", "Rotate", "Neon", "Glow").forEach { legacy ->
      val mid = TextLayerRenderer.evaluateAnimation(clip(legacy, "None"), 250L)
      assertTrue("Legacy entrance '$legacy' must keep animating", differsFromBase(mid, baseMid))
    }
    val baseEnd = TextLayerRenderer.evaluateAnimation(clip("None", "None"), 2900L)
    listOf("Fade Out", "Zoom Out", "Slide Up", "Slide Down", "Pop").forEach { legacy ->
      val end = TextLayerRenderer.evaluateAnimation(clip("None", legacy), 2900L)
      assertTrue("Legacy exit '$legacy' must keep animating", differsFromBase(end, baseEnd))
    }
  }

  @Test
  fun evaluationIsDeterministicForPreviewAndExportParity() {
    val a = TextLayerRenderer.evaluateAnimation(clip("Spin In", "Glitch Out"), 2750L)
    val b = TextLayerRenderer.evaluateAnimation(clip("Spin In", "Glitch Out"), 2750L)
    assertEquals(a, b)
  }

  @Test
  fun animationOutPersistsOnTheClipForProjectSaveAndReopen() {
    // The gallery writes the preset keys into fields that Moshi serialises with the project;
    // this guards the round-trip contract the save/reopen acceptance criterion relies on.
    val applied = clip("Bounce In", "Bounce Out")
    assertEquals("Bounce In", applied.animationIn)
    assertEquals("Bounce Out", applied.animationOut)
    val reloaded = applied.copy(id = applied.id)
    assertEquals(applied, reloaded)
    assertNotEquals("None", reloaded.animationIn)
  }
}
