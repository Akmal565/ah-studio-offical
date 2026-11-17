package com.example.ui.components.text

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.requiredHeight
import com.example.domain.model.TextClip
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Layout regression tests for the Text Tools -> Add Text -> Animate panel.
 *
 * Crash being guarded against (reported 2026-10-27, sdk 35):
 * "IllegalStateException: Vertically scrollable component was measured with an infinity
 * maximum height constraints" - the old AnimateSubToolView wrapped the preset gallery
 * (a LazyVerticalGrid) in its own Column(Modifier.verticalScroll()), so the grid was
 * measured with unbounded height and the app crashed the moment the Animate tab opened.
 *
 * The fix makes the gallery grid the panel's ONLY vertical scroller and moves the
 * Duration slider + animator controls inside it as a full-span footer item. These tests
 * compose the real AnimateSubToolView under the exact viewport constraints AddTextPanel
 * gives its sub-tools (Box(fillMaxWidth().heightIn(min = 168.dp, max = 280.dp))) and
 * would throw the same IllegalStateException if the nested-scroll structure ever comes
 * back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TextAnimateGalleryLayoutTest {

  @get:Rule
  val composeRule = createComposeRule()

  private fun testClip() = TextClip(
    id = "animate-layout-test-clip",
    text = "Hello",
    timelineStartMs = 0L,
    durationMs = 3000L
  )

  private fun setContent(currentClip: TextClip?) {
    // The gallery drives a live-animated clock (rememberTemplatePreviewClockMs loops on
    // withFrameNanos forever, which is correct on device). Freeze the test frame clock so
    // waitForIdle can actually settle - an auto-advancing clock never idles under Espresso
    // (AppNotIdleException after 60s) and layout assertions do not need animated frames.
    composeRule.mainClock.autoAdvance = false
    composeRule.setContent {
      MaterialTheme {
        // The exact host constraints of the Add Text panel's sub-tool viewport
        // (AddTextPanel: Box(Modifier.fillMaxWidth().heightIn(min = 168.dp, max = 280.dp))).
        Box(
          Modifier
            .fillMaxWidth()
            .width(360.dp)
            .heightIn(min = 168.dp, max = 280.dp)
        ) {
          AnimateSubToolView(
            currentClip = currentClip,
            onUpdateClip = {},
            onEnsureClip = { testClip() }
          )
        }
      }
    }
  }

  @Test
  fun animatePanelComposesUnderRealPanelConstraints_withoutInfiniteHeightCrash() {
    setContent(testClip())
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("animate_gallery_grid").assertExists()
    composeRule.onNodeWithTag("animate_card_None").assertExists()
  }

  @Test
  fun footerComposesInsideTheSingleScrollGrid() {
    // Regression guard for the footer slot mechanism: the Duration slider and the
    // per-animator editor ride inside the grid as a full-span footer item (instead of a
    // second, nested vertical scroll container, which is exactly the structure that
    // crashed the panel). A viewport tall enough for every preset composes the footer on
    // the first layout pass - no scrolling needed. Scrolling must not be used here: the
    // frozen test frame clock (autoAdvance = false, required because the gallery's live
    // clock never idles under Espresso) also freezes lazy-grid item composition during
    // scroll, so scrolled-in items would never appear and the matcher's diagnostic tree
    // dump OOMs the test JVM (CI runs 40630902959 / 40633172032).
    composeRule.mainClock.autoAdvance = false
    composeRule.setContent {
      MaterialTheme {
        // requiredHeight on purpose: the Robolectric activity window is only ~800px tall and
        // plain height() would be clamped to it, so the grid viewport would end before the
        // footer and the footer would never compose. requiredHeight measures the gallery at
        // 2400dp regardless of the window, so every preset row and the full-span footer
        // probe compose on the first layout pass.
        Box(Modifier.fillMaxWidth().width(360.dp).requiredHeight(2400.dp)) {
          TextAnimateGalleryView(
            currentClip = testClip(),
            onApplyIn = {},
            onApplyOut = {},
            onApplyCombo = { _, _ -> },
            footer = {
              Text(
                "Duration footer probe",
                modifier = Modifier.fillMaxWidth().testTag("animate_footer_probe")
              )
            }
          )
        }
      }
    }
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("animate_gallery_grid").assertExists()
    composeRule.onNodeWithTag("animate_footer_probe").assertExists()
  }

  @Test
  fun emptyClipStillComposesTheGalleryWithoutFooter() {
    setContent(null)
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("animate_gallery_grid").assertExists()
    composeRule.onNodeWithTag("animate_card_None").assertExists()
  }

  // ---------------------------------------------------------------------------------------
  // Per-preset duration control: gear on the selected card + one thin 1..100% line under it.
  // The panel itself must stay free of any always-visible duration/animator controls.
  // ---------------------------------------------------------------------------------------

  @Test
  fun settingsGearAppearsOnTheSelectedPresetAndNowhereElse() {
    setContent(
      testClip().copy(
        animationType = "Zoom In",
        animationIn = "Zoom In"
      )
    )
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("animate_card_settings_Zoom In").assertExists()
    composeRule.onNodeWithTag("animate_card_settings_None").assertDoesNotExist()
  }

  @Test
  fun noGearWhenNoPresetIsSelected() {
    setContent(testClip())
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("animate_card_settings_None").assertDoesNotExist()
  }

  @Test
  fun thinDurationLineComposesUnderTheSelectedPresetWithTheRightPercent() {
    // 1500ms of a 3000ms clip = exactly 50%. initialSettingsOpenFor seeds the gear-open
    // state directly (interaction + the frozen frame clock is exercised on device instead).
    composeRule.mainClock.autoAdvance = false
    composeRule.setContent {
      MaterialTheme {
        Box(Modifier.fillMaxWidth().width(360.dp).requiredHeight(2400.dp)) {
          TextAnimateGalleryView(
            currentClip = testClip().copy(
              animationType = "Zoom In",
              animationIn = "Zoom In",
              durationMs = 3000L,
              animDurationMs = 1500L
            ),
            onApplyIn = {},
            onApplyOut = {},
            onApplyCombo = { _, _ -> },
            onDurationPercent = {},
            initialSettingsOpenFor = "Zoom In"
          )
        }
      }
    }
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("animate_duration_slider_row").assertExists()
    composeRule.onNodeWithTag("animate_duration_percent_slider").assertExists()
    composeRule.onNodeWithText("50%").assertExists()
  }
}
