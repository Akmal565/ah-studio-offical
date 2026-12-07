package com.example.ui.components.ar

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.ahstudio.face.overlay.ArAdjustmentSpecs
import com.ahstudio.face.overlay.ArSliderMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric Compose UI tests for the redesigned professional AR sliders.
 *
 * Mounts the REAL `ArFilterAdjustmentControls` / `ArAdjustmentSlider` composables (the exact ones
 * `ArEffectSelectorPanel` binds to `StudioViewModel`) across compact, standard, large and tablet
 * widths, verifying non-overlapping rows, aligned fixed-width tracks, comfortable touch bands,
 * independent real-time updates, value-beside-label layout, and reset behaviour.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ArAdjustmentSliderUiTest {

  @get:Rule
  val rule = createComposeRule()

  private class Harness {
    var widthDp by mutableIntStateOf(360)
    var rtl by mutableStateOf(false)
    var scale by mutableFloatStateOf(1.25f)
    var offsetX by mutableFloatStateOf(0f)
    var offsetY by mutableFloatStateOf(-0.02f)
    var rotation by mutableFloatStateOf(0f)
    var opacity by mutableFloatStateOf(1f)
    val changes = mutableMapOf<String, Int>()

    fun bump(id: String) {
      changes[id] = (changes[id] ?: 0) + 1
    }

    fun resetAll() {
      scale = 1.25f
      offsetX = 0f
      offsetY = -0.02f
      rotation = 0f
      opacity = 1f
    }
  }

  @Composable
  private fun Harness.Content(reshapeMode: Boolean = false) {
    MaterialTheme {
      CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
        Box(
          Modifier
            .width(widthDp.dp)
            .padding(horizontal = ArSliderMetrics.SECTION_HORIZONTAL_PADDING_DP.dp)
        ) {
          if (reshapeMode) {
            Column(
              Modifier.fillMaxWidth(),
              verticalArrangement = Arrangement.spacedBy(ArSliderMetrics.ROW_SPACING_DP.dp),
            ) {
              for (spec in ArAdjustmentSpecs.RESHAPE_ORDER) {
                ReshapeRow(spec = spec, onChange = { bump(spec.id) })
              }
            }
          } else {
            ArFilterAdjustmentControls(
              scale = scale,
              offsetX = offsetX,
              offsetY = offsetY,
              rotation = rotation,
              opacity = opacity,
              defaultScale = 1.25f,
              defaultOffsetY = -0.02f,
              onScaleChange = { scale = it; bump("scale") },
              onOffsetXChange = { offsetX = it; bump("offset_x") },
              onOffsetYChange = { offsetY = it; bump("offset_y") },
              onRotationChange = { rotation = it; bump("rotation") },
              onOpacityChange = { opacity = it; bump("opacity") },
              onResetAll = { resetAll(); bump("reset_all") },
            )
          }
        }
      }
    }
  }

  @Composable
  private fun ReshapeRow(
    spec: com.ahstudio.face.overlay.ArAdjustmentSpec,
    onChange: () -> Unit,
  ) {
    var v by androidx.compose.runtime.remember(spec.id) { mutableFloatStateOf(0f) }
    ArAdjustmentSlider(
      spec = spec,
      value = v,
      onValueChange = { v = it; onChange() },
      sliderTestTag = "face_reshape_${spec.id}",
    )
  }

  private fun bounds(tag: String): DpRect = rule.onNodeWithTag(tag).getBoundsInRoot()

  /** This Compose version's [DpRect] has no width/height properties, and `width()` is the layout modifier. */
  private fun spanWidth(rect: DpRect): Float = (rect.right - rect.left).value

  private fun spanHeight(rect: DpRect): Float = (rect.bottom - rect.top).value

  private fun setProgress(tag: String, value: Float) {
    rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.SetProgress) { it(value) }
    rule.waitForIdle()
  }

  private fun assertRowStack(ids: List<String>, screenWidthDp: Int) {
    var previousBottom: Float? = null
    var expectedSliderLeft: Float? = null
    var expectedSliderRight: Float? = null
    for (id in ids) {
      val row = bounds("ar_row_$id")
      val slider = bounds(if (id in RESHAPE_IDS) "face_reshape_$id" else "ar_slider_$id")
      val value = bounds("ar_value_$id")

      // 1. Comfortable 40dp touch band + strict non-overlap with 4dp row spacing.
      assertEquals("$id touch height", ArSliderMetrics.TOUCH_ROW_HEIGHT_DP, spanHeight(row), 0.5f)
      previousBottom?.let { prev ->
        assertTrue("$id overlaps previous row", row.top.value >= prev + ArSliderMetrics.ROW_SPACING_DP - 0.5f)
      }
      previousBottom = row.bottom.value

      // 2. Fits inside the screen width without horizontal overflow.
      assertTrue("$id left < 0", row.left.value >= -0.5f)
      assertTrue("$id right $row exceeds screen $screenWidthDp", row.right.value <= screenWidthDp + 0.5f)

      // 3. Every slider track shares identical horizontal alignment + usable width.
      if (expectedSliderLeft == null) {
        expectedSliderLeft = slider.left.value
        expectedSliderRight = slider.right.value
      } else {
        assertEquals("$id slider left drifted", expectedSliderLeft!!, slider.left.value, 0.5f)
        assertEquals("$id slider right drifted", expectedSliderRight!!, slider.right.value, 0.5f)
      }
      assertTrue("$id slider too narrow: ${spanWidth(slider)}", spanWidth(slider) >= 120f)

      // 4. Value sits beside the label and never overlaps the track (left of it in LTR, right in RTL).
      val valueBesideTrack =
        value.right.value <= slider.left.value + 0.5f || slider.right.value <= value.left.value + 0.5f
      assertTrue("$id value overlaps slider", valueBesideTrack)
      assertTrue("$id value not beside label vertically", value.top.value < row.bottom.value && value.bottom.value > row.top.value)
    }
  }

  @Test
  fun filterRowsDoNotOverlapAndTracksStayAlignedAcrossScreenWidths() {
    val h = Harness()
    rule.setContent { h.Content() }
    val ids = listOf("scale", "offset_x", "offset_y", "rotation", "opacity")
    for (width in listOf(320, 360, 411, 480, 600, 840)) {
      rule.runOnIdle { h.widthDp = width }
      rule.waitForIdle()
      assertRowStack(ids, width)
    }
  }

  @Test
  fun rtlLayoutKeepsRowsNonOverlappingAndReadoutsAccurate() {
    val h = Harness()
    rule.setContent { h.Content() }
    rule.runOnIdle { h.rtl = true }
    rule.waitForIdle()
    assertRowStack(listOf("scale", "offset_x", "offset_y", "rotation", "opacity"), 360)
    setProgress("ar_slider_offset_x", -0.25f)
    rule.onNodeWithTag("ar_value_offset_x").assertTextEquals("-25%")
    assertEquals(-0.25f, h.offsetX, 1e-4f)
  }

  @Test
  fun adjustingOneParameterUpdatesOnlyItsOwnReadoutAndNeverResizesTrack() {
    val h = Harness()
    rule.setContent { h.Content() }

    // Defaults for Cyber Visor (scale 1.25, offsetY -0.02).
    rule.onNodeWithTag("ar_value_scale").assertTextEquals("125%")
    rule.onNodeWithTag("ar_value_offset_x").assertTextEquals("0%")
    rule.onNodeWithTag("ar_value_offset_y").assertTextEquals("-2%")
    rule.onNodeWithTag("ar_value_rotation").assertTextEquals("0°")
    rule.onNodeWithTag("ar_value_opacity").assertTextEquals("100%")

    val trackBefore = spanWidth(bounds("ar_slider_offset_x"))

    // Accessibility / programmatic progress on Offset X: 0% -> -50% (3 extra chars).
    setProgress("ar_slider_offset_x", -0.5f)
    rule.onNodeWithTag("ar_value_offset_x").assertTextEquals("-50%")
    assertEquals(-0.5f, h.offsetX, 1e-4f)
    assertEquals(1, h.changes["offset_x"] ?: 0)
    assertEquals(null, h.changes["scale"])
    assertEquals(null, h.changes["rotation"])
    // Track width must NOT change when the readout grows from "0%" to "-50%".
    assertEquals(trackBefore, spanWidth(bounds("ar_slider_offset_x")), 0.5f)

    // Real touch drag on Rotation thumb: grab near centre and drag right.
    val rotSlider = bounds("ar_slider_rotation")
    val startX = (rotSlider.left + rotSlider.right) / 2f
    val dragPx = with(rule.density) { 60.dp.toPx() }
    rule.onNodeWithTag("ar_slider_rotation").performTouchInput {
      swipe(
        start = center,
        end = center + androidx.compose.ui.geometry.Offset(dragPx, 0f),
        durationMillis = 300,
      )
    }
    rule.waitForIdle()
    assertTrue("rotation should increase clockwise on right swipe", h.rotation > 0f)
    rule.onNodeWithTag("ar_value_rotation").assert(hasText("°", substring = true))
    // Offset X untouched by Rotation drag; slider width unchanged (rotation moved away from centre).
    assertEquals(-0.5f, h.offsetX, 1e-4f)
    assertEquals(spanWidth(rotSlider), spanWidth(bounds("ar_slider_rotation")), 0.5f)
    // Avoid unused warning on startX documentation value; centre grab is verified by h.rotation > 0.
    assertTrue(startX > rotSlider.left)
  }

  @Test
  fun perRowResetDoubleTapAndResetAllRestoreRealDefaults() {
    val h = Harness()
    rule.setContent { h.Content() }

    rule.onNodeWithTag("ar_adjustments_reset_all").assertDoesNotExist()
    rule.onNodeWithTag("ar_reset_scale").assertDoesNotExist()

    setProgress("ar_slider_offset_x", 0.2f)
    setProgress("ar_slider_rotation", 45f)
    rule.onNodeWithTag("ar_value_offset_x").assertTextEquals("+20%")
    rule.onNodeWithTag("ar_value_rotation").assertTextEquals("+45°")
    rule.onNodeWithTag("ar_reset_offset_x").assertExists()
    rule.onNodeWithTag("ar_adjustments_reset_all").assertExists()

    // Per-row reset clears ONLY Offset X.
    rule.onNodeWithTag("ar_reset_offset_x").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("ar_value_offset_x").assertTextEquals("0%")
    rule.onNodeWithTag("ar_value_rotation").assertTextEquals("+45°")

    // Double-tap resets Rotation to neutral.
    rule.onNodeWithTag("ar_slider_rotation").performTouchInput { doubleClick(center) }
    rule.waitForIdle()
    rule.onNodeWithTag("ar_value_rotation").assertTextEquals("0°")

    // Section Reset restores filter-specific defaults (125% scale, -2% offset Y, 100% opacity).
    setProgress("ar_slider_scale", 1.8f)
    setProgress("ar_slider_offset_y", 0.3f)
    setProgress("ar_slider_opacity", 0.5f)
    rule.onNodeWithTag("ar_adjustments_reset_all").performClick()
    rule.waitForIdle()
    rule.onNodeWithTag("ar_value_scale").assertTextEquals("125%")
    rule.onNodeWithTag("ar_value_offset_y").assertTextEquals("-2%")
    rule.onNodeWithTag("ar_value_opacity").assertTextEquals("100%")
    rule.onNodeWithTag("ar_adjustments_reset_all").assertDoesNotExist()
  }

  @Test
  fun reshapeRowsUseSameSpacingAndIndependentCallbacksOnSmallScreens() {
    val h = Harness()
    h.widthDp = 320
    rule.setContent { h.Content(reshapeMode = true) }
    assertRowStack(RESHAPE_IDS, 320)

    setProgress("face_reshape_eyes", 0.63f)
    rule.onNodeWithTag("ar_value_eyes").assertTextEquals("63%")
    rule.onNodeWithTag("ar_value_slim").assertTextEquals("0%")
    assertEquals(1, h.changes["eyes"] ?: 0)
    assertEquals(null, h.changes["slim"])
  }

  @Test
  fun tapOnTrackSeeksToTouchedPosition() {
    val h = Harness()
    rule.setContent { h.Content() }
    // Tap near the left edge of the Opacity slider -> drops well below 100%.
    rule.onNodeWithTag("ar_slider_opacity").performTouchInput {
      click(androidx.compose.ui.geometry.Offset(width * 0.2f, centerY))
    }
    rule.waitForIdle()
    assertTrue("opacity should drop on left-side tap, was ${h.opacity}", h.opacity < 0.5f)
    assertEquals(1, h.changes["opacity"] ?: 0)
    assertEquals(null, h.changes["scale"])
  }

  private companion object {
    val RESHAPE_IDS = listOf("eyes", "slim", "jaw", "nose", "chin", "smile")
  }
}
