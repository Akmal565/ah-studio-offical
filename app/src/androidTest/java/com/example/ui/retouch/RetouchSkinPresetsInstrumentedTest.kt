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
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.engine.export.TestMp4Factory
import com.example.engine.effects.LookVerificationReport
import com.example.engine.retouch.core.RetouchCatalog
import com.example.engine.retouch.state.RetouchState
import com.example.ui.StudioViewModel
import com.example.ui.components.retouch.RetouchPanel
import com.example.ui.components.retouch.RetouchPreviewOverlay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * MANDATORY FUNCTIONAL VERIFICATION (device) for the Skin Retouch presets - the user's contract:
 * "Test every existing preset individually: 1. preset selection works, 2. the correct engine
 * method executes, 3. actual changes reach the engine state, 4. sliders work, 7. reset works,
 * and the timeline stores the effect non-destructively."
 *
 * Drives the REAL [RetouchPanel] (real ViewModel, real H.264 clip on the timeline) through ALL
 * 14 Skin catalog presets: select the card -> drag the universal adjustment slider (the exact
 * SetProgress semantics action a user's drag produces) -> assert the value landed in the clip's
 * retouch state AND the timeline JSON -> reset the tool -> assert the state removed the key.
 *
 * Any crash on any thread fails the test with the real stack (fatal handler), and every step is
 * stamped into look-verification.txt for the CI device summary.
 */
@RunWith(AndroidJUnit4::class)
class RetouchSkinPresetsInstrumentedTest {

  @get:Rule
  val rule = createComposeRule()

  private lateinit var app: Context
  private lateinit var vm: StudioViewModel
  private var videoFile: File? = null
  private var clipId: String? = null

  private val fatal = AtomicReference<Throwable?>()
  private var previousHandler: Thread.UncaughtExceptionHandler? = null

  @Before
  fun setUp() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    app = instrumentation.targetContext.applicationContext
    LookVerificationReport.section("Skin Retouch preset sweep (all presets, real panel, device)")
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
      File(app.cacheDir, "retouch-skin-${System.nanoTime()}.mp4"),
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
            modifier = Modifier.fillMaxWidth().height(380.dp).align(Alignment.BottomCenter),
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

  /**
   * The catalog label -> tool id pairs, asserted against the catalog itself so the device test
   * can never silently drift from what ships (a renamed/added preset fails here, not in QA).
   */
  private fun skinPresets(): List<Pair<String, String>> =
    RetouchCatalog.SKIN_TOOLS.map { it.label to it.id }.also {
      assertEquals("the Skin Retouch panel ships 14 presets", 14, it.size)
    }

  @Test
  fun skinPresetSweep_everyPresetSelectsSliderWritesResets() {
    onMain {
      vm = StudioViewModel(app as android.app.Application)
      clipId = vm.timelineEngine.addVideoClip(
        uri = Uri.fromFile(videoFile).toString(),
        name = "retouch_skin_sweep.mp4",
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

    val gallery = rule.onNode(hasTestTag("retouch_tool_gallery"))
    var selectedAny = false
    for ((index, preset) in skinPresets().withIndex()) {
      val (label, toolId) = preset

      // 1. Preset selection through the REAL gallery (scroll the overflowed grid first).
      gallery.performScrollToNode(hasText(label))
      rule.waitForIdle()
      rule.onNodeWithText(label).performClick()
      rule.waitUntil(5_000) { rule.onAllNodes(sliderNodes).fetchSemanticsNodes().isNotEmpty() }
      rule.waitForIdle()

      // 2.+3.+4. Slider -> real engine state -> timeline JSON (non-destructive store).
      rule.onAllNodes(sliderNodes)[0].performSemanticsAction(SemanticsActions.SetProgress) { it(63f) }
      rule.waitForIdle()
      var applied = 0f
      var storedJson: String? = null
      onMain {
        val state = vm.retouchStateOf(clipId)
        applied = state.faceState(RetouchState.FACE_PRIMARY).skin[toolId] ?: 0f
        storedJson = vm.timelineEngine.timeline.value.let { tl ->
          (tl.videoClips + tl.overlayClips).firstOrNull { it.id == clipId }?.retouchJson
        }
      }
      LookVerificationReport.line(
        "preset[$index] '$label' ($toolId): skin=$applied json=${storedJson != null}"
      )
      assertEquals("preset '$label' slider=63 must write the engine state", 0.63f, applied, 0.01f)
      assertNotNull("preset '$label' must persist into the clip's retouch JSON", storedJson)
      assertTrue("preset '$label' json must encode the tool", storedJson!!.contains(toolId))
      selectedAny = true

      // 5. Reset THIS tool through the real control bar; the state must drop the key again.
      rule.onNodeWithContentDescription("Reset this tool").performClick()
      rule.waitForIdle()
      var after = 0f
      onMain { after = vm.retouchStateOf(clipId).faceState(RetouchState.FACE_PRIMARY).skin[toolId] ?: 0f }
      assertEquals("preset '$label' reset must clear its engine value", 0f, after, 1e-4f)
      assertNoFatalYet()
    }
    assertTrue("sweep must have exercised presets", selectedAny)

    // Final: the whole skin layer returns to identity (state honest, render passes through).
    val finalState = vm.retouchStateOf(clipId)
    assertTrue("all skin presets reset -> identity state", finalState.isIdentity())
    LookVerificationReport.line("PASS: all 14 Skin presets select, write-through, persist, and reset")
  }

  @Test
  fun skinSlider_updatesWhileClipSelected_andResetAllClearsEverything() {
    onMain {
      vm = StudioViewModel(app as android.app.Application)
      clipId = vm.timelineEngine.addVideoClip(
        uri = Uri.fromFile(videoFile).toString(),
        name = "retouch_skin_resetall.mp4",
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

    // Apply three different presets, then "Reset all" once.
    val gallery = rule.onNode(hasTestTag("retouch_tool_gallery"))
    for (label in listOf("AI Skin Smooth", "Wrinkle Reduction", "Dark Circles")) {
      gallery.performScrollToNode(hasText(label))
      rule.waitForIdle()
      rule.onNodeWithText(label).performClick()
      rule.waitUntil(5_000) { rule.onAllNodes(sliderNodes).fetchSemanticsNodes().isNotEmpty() }
      rule.onAllNodes(sliderNodes)[0].performSemanticsAction(SemanticsActions.SetProgress) { it(80f) }
      rule.waitForIdle()
    }
    var identity = false
    onMain { identity = vm.retouchStateOf(clipId).isIdentity() }
    assertFalse("three applied presets must not be identity", identity)

    // "Reset all" is a two-step control (first tap arms the "Sure?" confirm, second commits).
    // The armed state auto-reverts after 3s, so the confirm click must target "Sure?" itself -
    // re-querying "Reset all" races the revert on a slow emulator (the armed text is gone).
    rule.onAllNodesWithText("Reset all")[0].performClick()
    rule.waitUntil(5_000) { rule.onAllNodesWithText("Sure?").fetchSemanticsNodes().isNotEmpty() }
    rule.waitForIdle()
    rule.onAllNodesWithText("Sure?")[0].performClick()
    rule.waitForIdle()
    onMain { identity = vm.retouchStateOf(clipId).isIdentity() }
    assertTrue("Reset all must return the clip to identity", identity)
    assertNoFatalYet()
    LookVerificationReport.line("PASS: Reset all clears a multi-preset skin state")
  }
}
