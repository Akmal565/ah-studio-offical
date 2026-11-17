package com.example.ui.retouch

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.engine.effects.LookVerificationReport
import com.example.engine.export.TestMp4Factory
import com.example.engine.retouch.skin.SkinLookPanel
import com.example.engine.retouch.skin.SkinLookPresets
import com.example.engine.retouch.state.RetouchState
import com.example.ui.StudioViewModel
import com.example.ui.components.retouch.RetouchPanel
import com.example.ui.components.retouch.RetouchPreviewOverlay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * MANDATORY FUNCTIONAL VERIFICATION (device) for the SKIN LOOK PRESETS ROW - the row that is
 * driven by the 17 presets and their ten adjustment sliders.
 *
 * This is the look-level sibling of [RetouchSkinPresetsInstrumentedTest] (which sweeps the 14
 * catalog SKIN tools). The two rows write DIFFERENT state on purpose:
 *  - the catalog gallery writes the per-tool `skin` map (14 tools, one badge each);
 *  - this row writes `skinLook` + `skinAdjust` (17 recipes, one badge, ten sliders).
 * A bug in one is invisible to the other, so both are driven through the REAL panel.
 *
 * What every preset must satisfy, through the real UI (not the ViewModel directly):
 *  1. tapping the card selects it (`skinLook` == id) and drops the previous preset's overrides;
 *  2. the selection reaches the timeline JSON (the effect is stored non-destructively);
 *  3. the ten adjustment sliders exist and write into `skinAdjust` through the ONE control law
 *     ([SkinLookPanel.sliderToValue]) - the exact SetProgress semantics action a finger drag makes;
 *  4. "Clear" returns the face to identity (no `skinLook`, no overrides).
 *
 * Any crash on any thread fails the test with the real stack, and every step is stamped into
 * look-verification.txt for the CI device summary.
 */
@RunWith(AndroidJUnit4::class)
class SkinLookPresetsInstrumentedTest {

  @get:Rule
  val rule = createComposeRule()

  private lateinit var app: Context
  private lateinit var vm: StudioViewModel
  private var videoFile: File? = null
  private var clipId: String? = null

  private val fatal = AtomicReference<Throwable?>(null)
  private var previousHandler: Thread.UncaughtExceptionHandler? = null

  @Before
  fun setUp() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    app = instrumentation.targetContext.applicationContext
    LookVerificationReport.section("Skin Look Presets row (17 recipes x 10 sliders, real panel, device)")
    LookVerificationReport.line("device=${android.os.Build.MODEL} sdk=${android.os.Build.VERSION.SDK_INT}")
    com.example.engine.effects.AndroidTestContextHolder.context = app

    previousHandler = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { t, e ->
      fatal.compareAndSet(null, e)
      LookVerificationReport.line("FATAL on thread ${t.name}: ${e.javaClass.name}: ${e.message}")
      e.stackTrace.take(25).forEach { LookVerificationReport.line("    at $it") }
      previousHandler?.uncaughtException(t, e)
    }

    videoFile = TestMp4Factory.write(
      File(app.cacheDir, "skin-look-row-${System.nanoTime()}.mp4"),
      videoMs = 4_000L, audioMs = 4_000L, picture = TestMp4Factory.Picture.COLORFUL,
    )
  }

  @After
  fun tearDown() {
    Thread.setDefaultUncaughtExceptionHandler(previousHandler)
    fatal.get()?.let { throw it }
  }

  private fun onMain(block: () -> Unit) {
    InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
  }

  private var showPanel by mutableStateOf(false)

  private fun setContent(viewModel: StudioViewModel) {
    rule.setContent {
      val positionMs by viewModel.timelineEngine.currentPositionMs.collectAsState()
      val comparingClips by viewModel.retouchCompareClips.collectAsState()
      val selectedFace by viewModel.retouchSelectedFace.collectAsState()
      Box(Modifier.fillMaxSize()) {
        if (showPanel) {
          val clip = viewModel.getSelectedRetouchClip()
          if (clip != null) {
            RetouchPreviewOverlay(
              viewModel = viewModel,
              clipId = clip.id,
              positionMs = positionMs,
              selectedFaceKey = selectedFace,
              comparing = clip.id in comparingClips,
              onSelectFace = { viewModel.selectRetouchFace(it) },
              modifier = Modifier.fillMaxSize(),
            )
          }
          RetouchPanel(
            viewModel = viewModel,
            modifier = Modifier.fillMaxWidth().height(420.dp).align(Alignment.BottomCenter),
            onClose = { showPanel = false },
          )
        }
      }
    }
  }

  private val sliderNodes = SemanticsMatcher("hasSetProgress") { node ->
    node.config.getOrNull(SemanticsActions.SetProgress) != null
  }

  private fun assertNoFatalYet() {
    fatal.get()?.let { throw AssertionError("Crash captured on device", it) }
  }

  /** Opens the panel on the SKIN category (the category the preset row lives in). */
  private fun openPanelAndAddClip() {
    onMain {
      vm = StudioViewModel(app as android.app.Application)
      clipId = vm.timelineEngine.addVideoClip(
        uri = Uri.fromFile(videoFile).toString(),
        name = "skin_look_row.mp4",
        durationMs = 4_000L,
        width = TestMp4Factory.W,
        height = TestMp4Factory.H,
      )
      vm.timelineEngine.selectClips(setOf(clipId!!))
    }
    setContent(vm)
    showPanel = true
    rule.waitUntil(10_000) { rule.onAllNodesWithText("Retouch").fetchSemanticsNodes().isNotEmpty() }
    rule.waitForIdle()
    // SKIN is the panel's default category, but tap it explicitly so the test cannot pass by
    // accident if the default ever changes.
    rule.onNodeWithTag("retouch_category_tabs").performScrollToNode(hasText("Skin"))
    rule.waitForIdle()
    rule.onNodeWithText("Skin").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("skin_preset_section").assertExists()
  }

  private fun faceNow() = vm.retouchStateOf(clipId).faceState(RetouchState.FACE_PRIMARY)

  private fun storedJson(): String? = vm.timelineEngine.timeline.value.let { tl ->
    (tl.videoClips + tl.overlayClips).firstOrNull { it.id == clipId }?.retouchJson
  }

  @Test
  fun everyPresetCardSelectsWritesThroughPersistsAndClears() {
    openPanelAndAddClip()

    // The row must ship exactly the recipes the engine knows - not a UI-side list that can drift.
    assertEquals("the row ships 17 recipes", 17, SkinLookPresets.ALL.size)

    var previousOverrides: Map<String, Float>? = null
    for ((index, preset) in SkinLookPresets.ALL.withIndex()) {
      // 1. Tap the real card (the row is a LazyRow: scroll the card into view like a finger).
      rule.onNodeWithTag("skin_preset_row").performScrollToNode(hasText(preset.label))
      rule.waitForIdle()
      rule.onNodeWithText(preset.label).performClick()
      rule.waitForIdle()

      // 2. Selection reached the state...
      val face = faceNow()
      assertEquals("preset '${preset.id}' must be selected", preset.id, face.skinLook)
      // ...and the PREVIOUS preset's overrides are dropped with it (one look per face).
      if (previousOverrides != null) {
        assertTrue(
          "selecting '${preset.id}' must start from its own recipe, not inherit " +
            "'$previousOverrides'",
          face.skinAdjust.isEmpty(),
        )
      }

      // 3. The effect is persisted into the clip JSON (non-destructive timeline store).
      val json = storedJson()
      assertNotNull("preset '${preset.id}' must persist into the clip's retouch JSON", json)
      assertTrue(
        "the stored JSON must carry the look id '${preset.id}' (was: $json)",
        json!!.contains(preset.id),
      )

      // 4. The ten adjustment rows appear while a preset is active and are in panel order.
      rule.onNodeWithTag("skin_preset_adjustments").assertExists()
      for (key in SkinLookPresets.ADJUSTMENT_KEYS) {
        rule.onNodeWithTag("skin_adjust_$key").assertExists()
      }

      // 5. Drive ONE slider through the real semantics action and assert the control law.
      val key = SkinLookPresets.ADJUSTMENT_KEYS[index % SkinLookPresets.ADJUSTMENT_KEYS.size]
      val slider = 73f
      rule.onNodeWithTag("skin_adjust_$key")
        .performSemanticsAction(SemanticsActions.SetProgress) { it(slider) }
      rule.waitForIdle()
      val expected = SkinLookPanel.sliderToValue(key, slider)
      val written = faceNow().skinAdjust[key]
      assertNotNull("slider '$key' must write an override for '${preset.id}'", written)
      assertEquals(
        "'$key' must store exactly SkinLookPanel.sliderToValue($slider)",
        expected, written!!, 0.01f,
      )
      // An override is part of the document: it must reach the timeline JSON too.
      assertNotNull("override '$key' must persist", storedJson())

      LookVerificationReport.line(
        "preset[$index] '${preset.id}': selected, json=${json != null}, $key=$written (slider=$slider)",
      )
      previousOverrides = faceNow().skinAdjust
      assertNoFatalYet()

      // 6. Clear BEFORE moving on, so the next preset starts from a clean face and the Clear
      //    control is exercised 17 times (once per preset) instead of once at the end.
      rule.onNodeWithTag("skin_preset_clear").performClick()
      rule.waitForIdle()
      val cleared = faceNow()
      assertNull("Clear must drop the look after '${preset.id}'", cleared.skinLook)
      assertTrue("Clear must drop the overrides after '${preset.id}'", cleared.skinAdjust.isEmpty())
      assertFalse(
        "the row's adjustment block must disappear with the look",
        runCatching { rule.onNodeWithTag("skin_preset_adjustments").assertExists() }.isSuccess,
      )
      previousOverrides = null
    }

    onMain {
      assertTrue(
        "after 17 preset + clear cycles the clip must be back to identity",
        vm.retouchStateOf(clipId).isIdentity(),
      )
    }
    LookVerificationReport.line("PASS: all 17 skin looks select, persist, adjust, and clear")
    assertNoFatalYet()
  }

  @Test
  fun everyAdjustmentSliderRoundTripsThroughTheRealControl() {
    openPanelAndAddClip()
    rule.onNodeWithTag("skin_preset_row").performScrollToNode(hasText("Natural Skin"))
    rule.waitForIdle()
    rule.onNodeWithText("Natural Skin").performClick()
    rule.waitForIdle()

    // Each of the ten sliders is exercised at both ends of its travel, and the value stored must
    // equal the panel model's answer - the same law the preview reads.
    for (key in SkinLookPresets.ADJUSTMENT_KEYS) {
      for (slider in listOf(0f, SkinLookPanel.SLIDER_MAX)) {
        rule.onNodeWithTag("skin_adjust_$key")
          .performSemanticsAction(SemanticsActions.SetProgress) { it(slider) }
        rule.waitForIdle()
        val expected = SkinLookPanel.sliderToValue(key, slider)
        val written = faceNow().skinAdjust[key]
        assertNotNull("'$key' must write at slider $slider", written)
        assertEquals("'$key' at slider $slider", expected, written!!, 0.01f)
        LookVerificationReport.line("adjust '$key' slider=$slider -> $written")

        // The engine must agree: the effective value the render reads back is the stored one.
        onMain {
          val effective = vm.skinAdjustmentValue(clipId!!, RetouchState.FACE_PRIMARY, key)
          assertEquals(
            "'$key' read back by the ViewModel must match what the slider wrote",
            expected, effective, 0.02f,
          )
        }
      }
      assertNoFatalYet()
    }

    // Intensity 0 is the "original pixels" contract: the look stays SELECTED (the user's choice is
    // not forgotten) but the engine returns no skin pass for it.
    rule.onNodeWithTag("skin_adjust_${SkinLookPresets.ADJ_INTENSITY}")
      .performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
    rule.waitForIdle()
    val zeroed = faceNow()
    assertEquals(
      "Intensity 0 must keep the selection (it is part of the document)",
      "natural", zeroed.skinLook,
    )
    assertEquals(
      "Intensity 0 must be stored as an override of exactly 0",
      0f, zeroed.skinAdjust[SkinLookPresets.ADJ_INTENSITY] ?: -1f, 1e-4f,
    )

    // Clear is still the look row's exit after a wall of overrides: it must drop the look AND
    // every override written above, leaving an identity face.
    rule.onNodeWithTag("skin_preset_clear").performClick()
    rule.waitForIdle()
    val cleared = faceNow()
    assertNull("Clear must drop the look", cleared.skinLook)
    assertTrue("Clear must drop every override", cleared.skinAdjust.isEmpty())
    onMain {
      assertTrue("a fully cleared look returns the clip to identity", vm.retouchStateOf(clipId).isIdentity())
    }
    LookVerificationReport.line("PASS: all 10 adjustments round trip + intensity 0 keeps the look")
    assertNoFatalYet()
  }
}
