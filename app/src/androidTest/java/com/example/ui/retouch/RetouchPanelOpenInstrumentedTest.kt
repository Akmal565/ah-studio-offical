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
import com.example.engine.export.TestMp4Factory
import com.example.engine.retouch.core.RetouchCategory
import com.example.engine.retouch.state.RetouchState
import com.example.engine.effects.LookVerificationReport
import com.example.ui.StudioViewModel
import com.example.ui.components.retouch.RetouchPanel
import com.example.ui.components.retouch.RetouchPreviewOverlay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The user-reported crash, reproduced on a real emulator with the REAL production UI:
 *
 *   "JB retouch tools panel open krty Han to app crash ho jati ha"
 *   (opening the Retouch tools panel crashes the app)
 *
 * This test hosts the REAL [RetouchPanel] and the REAL [RetouchPreviewOverlay] (the exact two
 * composables EditorScreen composes when the Retouch tab opens) on top of the REAL
 * [StudioViewModel] with a REAL H.264 mp4 on the timeline. It then drives every scenario the
 * fix task lists:
 *
 *   1. open immediately after launching the editor      -> openImmediately_noCrash
 *   2. open/close 10 consecutive times                  -> openCloseTenTimes_noCrash
 *   3. open while the video is playing                  -> openWhilePlaying_noCrash
 *   4. open with a selected video clip                  -> openWithSelectedClip_panelDrivesRealEngine
 *   5. open when no clip is selected                    -> openWithNoClip_noCrash
 *   6. switch between ALL Retouch categories            -> switchThroughAllCategories_noCrash
 *   7. open/close repeatedly (with applied effects)     -> applyRemoveEffects_stateIsHonest (reopen pass)
 *   8. low-memory behaviour (proxy: heavy detection churn
 *      while the panel is open, process must survive)   -> detectionChurn_noCrash
 *   9. apply and then remove Retouch effects            -> applyRemoveEffects_stateIsHonest
 *
 * A crash ANYWHERE (composition, draw, ML init, engine wiring) fails the owning test with the
 * real stack trace and appears in logcat as FATAL EXCEPTION - that is the evidence this file
 * exists to produce. Every stage is stamped into look-verification.txt for the CI summary.
 */
@RunWith(AndroidJUnit4::class)
class RetouchPanelOpenInstrumentedTest {

  @get:Rule
  val rule = createComposeRule()

  private lateinit var app: Context
  private lateinit var vm: StudioViewModel
  private var videoFile: File? = null
  private var clipId: String? = null

  /** Uncaught throwables captured from ANY thread (compose worker, mesh pool, GL thread). */
  private val fatal = AtomicReference<Throwable?>()
  private var previousHandler: Thread.UncaughtExceptionHandler? = null

  @Before
  fun setUp() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    app = instrumentation.targetContext.applicationContext
    LookVerificationReport.section("Retouch panel open (real UI + real ViewModel on device)")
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
      File(app.cacheDir, "retouch-open-${System.nanoTime()}.mp4"),
      videoMs = 4_000L, audioMs = 4_000L, picture = TestMp4Factory.Picture.COLORFUL,
    )
    LookVerificationReport.line("test mp4 = ${videoFile!!.absolutePath} (${videoFile!!.length()} bytes)")
  }

  @After
  fun tearDown() {
    Thread.setDefaultUncaughtExceptionHandler(previousHandler)
    fatal.get()?.let { throw it }
  }

  // --- harness ---------------------------------------------------------------------------------

  /**
   * Production runs StudioViewModel (and its eagerly-built playback engine incl. ExoPlayer) on
   * the MAIN thread (ViewModelProvider). The instrumentation thread is NOT main, and Media3's
   * ExoPlayerImpl.verifyApplicationThread throws IllegalStateException on the first off-main
   * player call - a HARNESS bug that masked the real panel behaviour (CI run 41460346989:
   * 8/8 failed with "Player is accessed on the wrong thread"). Every ViewModel / timeline
   * state mutation below goes through the main thread exactly like production; only
   * retouchPreviewFaces stays off-main (the detection stack is designed for the background
   * analysis pool, mirroring the real playback-thread callers).
   */
  private fun onMain(block: () -> Unit) {
    InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
  }

  private fun newViewModelWithClip(): StudioViewModel {
    onMain {
      vm = StudioViewModel(app as android.app.Application)
      clipId = vm.timelineEngine.addVideoClip(
        uri = Uri.fromFile(videoFile).toString(),
        name = "retouch_test_clip.mp4",
        durationMs = 4_000L,
        width = TestMp4Factory.W,
        height = TestMp4Factory.H,
      )
      vm.timelineEngine.selectClips(setOf(clipId!!))
    }
    LookVerificationReport.line("clip added + selected: $clipId")
    return vm
  }

  /** Composes EXACTLY what EditorScreen composes when the Retouch tab is active. */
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
            // Preview overlay first (same order as EditorScreen: drawn over the preview area).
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
            modifier = Modifier.fillMaxWidth().height(300.dp).align(Alignment.BottomCenter),
            onClose = { showPanel = false },
          )
        }
      }
    }
  }

  private fun openPanel(viewModel: StudioViewModel) {
    showPanel = true
    rule.waitUntil(10_000) {
      rule.onAllNodesWithText("Retouch").fetchSemanticsNodes().isNotEmpty()
    }
    rule.waitForIdle()
    LookVerificationReport.line("panel composed (open)")
  }

  private fun closePanelViaApply() {
    // The Apply button closes the panel through the production path (compare cleared + onClose).
    rule.onNodeWithText("Apply").performClick()
    rule.waitUntil(10_000) {
      rule.onAllNodesWithText("Retouch").fetchSemanticsNodes().isEmpty()
    }
    rule.waitForIdle()
    LookVerificationReport.line("panel closed (Apply path)")
  }

  private val sliderNodes = SemanticsMatcher("hasSetProgress") { node ->
    node.config.getOrNull(SemanticsActions.SetProgress) != null
  }

  private fun assertNoFatalYet() {
    fatal.get()?.let { throw AssertionError("Crash captured on device", it) }
  }

  // --- 1. open immediately -----------------------------------------------------------------------

  @Test
  fun openImmediately_noCrash() {
    val viewModel = newViewModelWithClip()
    setContent(viewModel)
    openPanel(viewModel)
    rule.onNodeWithText("Skin").assertExists()
    rule.onNodeWithText("Advanced").assertExists()
    LookVerificationReport.line("PASS scenario 1: open immediately after editor launch")
    assertNoFatalYet()
  }

  // --- 2+7. open/close 10 consecutive times ------------------------------------------------------

  @Test
  fun openCloseTenTimes_noCrash() {
    val viewModel = newViewModelWithClip()
    setContent(viewModel)
    repeat(10) { i ->
      openPanel(viewModel)
      rule.onNodeWithText("Skin").assertExists()
      // Real tool interaction between cycles so every open re-runs the gallery + state decode.
      rule.onNodeWithText("AI Skin Smooth").performClick()
      closePanelViaApply()
      assertNoFatalYet()
      LookVerificationReport.line("cycle ${i + 1}/10 ok")
    }
    LookVerificationReport.line("PASS scenarios 2+7: open/close 10x consecutive")
  }

  // --- 3. open while playing ---------------------------------------------------------------------

  @Test
  fun openWhilePlaying_noCrash() {
    val viewModel = newViewModelWithClip()
    setContent(viewModel)
    // The authoritative playhead in the real app is the MasterPlaybackClock inside the playback
    // engine; its position is mirrored into the timeline transport. In this standalone host the
    // engine is not started (no preview surface), so the scenario drives the SAME position stream
    // the panel consumes - the exact per-frame recomposition the panel must survive while playing.
    onMain { viewModel.timelineEngine.play() }
    val tickerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
    var ticking = true
    tickerScope.launch {
      var pos = viewModel.timelineEngine.currentPositionMs.value
      while (ticking && pos < 3_800L) {
        pos += 33L
        // Mirrors the REAL playback-thread -> transport mirror (updatePlayheadFromPlayback is
        // the exact function the production player clock calls from ITS thread).
        viewModel.timelineEngine.updatePlayheadFromPlayback(pos)
        kotlinx.coroutines.delay(33)
      }
    }
    rule.waitUntil(10_000) { viewModel.timelineEngine.currentPositionMs.value > 200 }
    LookVerificationReport.line("playhead moving: ${viewModel.timelineEngine.currentPositionMs.value}ms")
    openPanel(viewModel)
    // Keep the panel open while the playhead churns: this exercises the face-count remember
    // invalidation + overlay detection polling + live recomposition of the whole gallery.
    Thread.sleep(1_500)
    ticking = false
    onMain { viewModel.timelineEngine.pause() }
    rule.waitForIdle()
    rule.onNodeWithText("Skin").assertExists()
    tickerScope.cancel()
    LookVerificationReport.line("PASS scenario 3: opened while video playing, pos=${viewModel.timelineEngine.currentPositionMs.value}ms")
    assertNoFatalYet()
  }

  // --- 4. selected clip drives the REAL engine ---------------------------------------------------

  @Test
  fun openWithSelectedClip_panelDrivesRealEngine() {
    val viewModel = newViewModelWithClip()
    setContent(viewModel)
    openPanel(viewModel)

    // Select the AI Skin Smooth card through the REAL UI and drag its REAL slider.
    rule.onNodeWithText("AI Skin Smooth").performClick()
    rule.waitUntil(5_000) { rule.onAllNodes(sliderNodes).fetchSemanticsNodes().isNotEmpty() }
    rule.onAllNodes(sliderNodes)[0].performSemanticsAction(SemanticsActions.SetProgress) { it(50f) }
    rule.waitForIdle()

    val state = viewModel.retouchStateOf(clipId)
    val applied = state.faceState(RetouchState.FACE_PRIMARY).skin["smooth"] ?: 0f
    LookVerificationReport.line("engine state after slider=50: skin.smooth=$applied")
    assertTrue("slider must write the real engine state", applied > 0.15f)
    LookVerificationReport.line("PASS scenario 4: selected clip + real engine write-through")
    assertNoFatalYet()
  }

  // --- 5. no clip selected ------------------------------------------------------------------------

  @Test
  fun openWithNoClip_noCrash() {
    onMain { vm = StudioViewModel(app as android.app.Application) }
    clipId = null
    setContent(vm)
    openPanel(vm)
    rule.onNodeWithText("Select a clip to retouch").assertExists()
    LookVerificationReport.line("PASS scenario 5: no clip selected -> graceful message, no crash")
    assertNoFatalYet()
  }

  // --- 6. ALL categories --------------------------------------------------------------------------

  @Test
  fun switchThroughAllCategories_noCrash() {
    val viewModel = newViewModelWithClip()
    setContent(viewModel)
    openPanel(viewModel)

    val firstToolOf = mapOf(
      "Skin" to "AI Skin Smooth",
      "Face" to "Face Slim",
      "Eyes & Lips" to "Eye Brighten",
      "Makeup" to "Foundation",
      "Hair" to "Hair Smooth",
      "Body" to "Body Slim",
      "Relighting" to "AI Relighting",
      "Cleanup" to "Remove Objects",
      "Advanced" to "Master Strength",
    )
    firstToolOf.forEach { (category, firstTool) ->
      // 9 tabs overflow the panel width: the tab row is horizontally scrollable, so a tab past
      // the viewport edge has semantics but its touch position overlaps a DIFFERENT visible
      // tab - the click then lands on the wrong category and the expected first tool never
      // renders (device run: Cleanup clicked, Advanced shown). Scroll the row to the tab first,
      // exactly like the user's finger does.
      rule.onNodeWithTag("retouch_category_tabs").performScrollToNode(hasText(category))
      rule.waitForIdle()
      rule.onNodeWithText(category).performClick()
      rule.waitForIdle()
      rule.onNodeWithText(firstTool).assertExists()
      // Select one tool per category so every gallery card + slider mapping is exercised.
      rule.onNodeWithText(firstTool).performClick()
      rule.waitForIdle()
      LookVerificationReport.line("category '$category' ok (first tool '$firstTool' present + selectable)")
      assertNoFatalYet()
    }
    LookVerificationReport.line("PASS scenario 6: all 9 categories render + select")
  }

  // --- 8. detection churn under the open panel (low-memory proxy) ----------------------------------

  @Test
  fun detectionChurn_noCrash() {
    val viewModel = newViewModelWithClip()
    setContent(viewModel)
    openPanel(viewModel)

    // Stress the exact stack the panel arms on open (retriever decode + ML mesh + tracker caches)
    // with concurrent requests across many timestamps - the memory-pressure proxy for scenario 8.
    val pool = Executors.newFixedThreadPool(3)
    val done = pool.submit<List<Int>> {
      (0 until 90).map { i ->
        val pos = (i * 40L) % 3_900L
        onMain { viewModel.timelineEngine.setPosition(pos, snap = false) }
        vm.retouchPreviewFaces(clipId!!).size
      }
    }
    val sizes = done.get(90, TimeUnit.SECONDS)
    pool.shutdown()
    assertTrue("detection stack must answer without crashing", sizes.isNotEmpty())
    LookVerificationReport.line("detection churn: ${sizes.size} probes, face counts=${sizes.distinct()}")
    rule.waitForIdle()
    rule.onNodeWithText("Skin").assertExists()
    LookVerificationReport.line("PASS scenario 8 (proxy): heavy detection churn under open panel")
    assertNoFatalYet()
  }

  // --- 9. apply + remove effects -------------------------------------------------------------------

  @Test
  fun applyRemoveEffects_stateIsHonest() {
    val viewModel = newViewModelWithClip()
    setContent(viewModel)
    openPanel(viewModel)

    // Apply a multi-effect stack through the real ViewModel API (what the sliders call -
    // on MAIN, exactly where the Compose slider callbacks run in production).
    onMain {
      viewModel.setRetouchTool(clipId!!, RetouchState.FACE_PRIMARY, RetouchCategory.SKIN, "smooth", 0.6f)
      viewModel.setRetouchTool(clipId!!, RetouchState.FACE_PRIMARY, RetouchCategory.SKIN, "dark_circle", 0.4f)
      viewModel.setRetouchTool(clipId!!, RetouchState.FACE_PRIMARY, RetouchCategory.FACE, "slim", 0.3f)
    }
    rule.waitForIdle()
    val applied = viewModel.retouchStateOf(clipId!!)
    assertEquals(0.6f, applied.faceState(RetouchState.FACE_PRIMARY).skin["smooth"]!!, 0.001f)
    assertEquals(0.3f, applied.faceState(RetouchState.FACE_PRIMARY).face["slim"]!!, 0.001f)
    assertNotNull("applied state must persist on the clip", viewModel.getSelectedRetouchClip()?.retouchJson)

    // Remove everything (Reset all) and verify the state is truly identity again.
    onMain { viewModel.resetAllRetouch(clipId!!) }
    rule.waitForIdle()
    val cleared = viewModel.retouchStateOf(clipId!!)
    assertTrue("after reset the state must be identity", cleared.isIdentity())

    // Reopen after removal: the panel must still open cleanly (scenario 9's reopen path).
    closePanelViaApply()
    openPanel(viewModel)
    rule.onNodeWithText("Skin").assertExists()
    LookVerificationReport.line("PASS scenario 9: apply -> persisted -> reset -> identity -> reopen ok")
    assertNoFatalYet()
  }
}
