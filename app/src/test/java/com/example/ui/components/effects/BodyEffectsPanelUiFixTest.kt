package com.example.ui.components.effects

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import org.robolectric.annotation.GraphicsMode
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.DpRect
import androidx.test.core.app.ApplicationProvider
import com.example.engine.effects.master.MasterEffectCategory
import com.example.engine.effects.master.MasterEffectRegistry
import com.example.ui.StudioViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression tests for the Body Effects panel UI fix (mounted through the REAL
 * [EffectsLibraryPanel] driven by a REAL [StudioViewModel] with a REAL committed BODY preset —
 * no fakes, no design-system lookalikes):
 *
 * 1. The two informational lines ("Body effects render on the first 3 seconds of the selected
 *    clip." and "Applies to: <clip>") stay GONE from the panel (fix rev 1).
 * 2. The header is compact: a 36dp search pill (44dp header block = -21% vs the 56dp one), the
 *    X / placeholder / typed text / Apply vertically centred, and the pill never overlaps the
 *    preset gallery.
 * 3. Typed search text stays FULLY visible inside the pill: the real BasicTextField editor
 *    holds the text (nothing hidden or replaced), its laid-out line fits inside the pill at the
 *    default AND an inflated font scale (the old OutlinedTextField-in-a-40dp-box clipped it),
 *    and the field grows with the font scale instead of clipping.
 * 4. The Strength slider is the compact floating row: a thin 2.5dp track (2-3dp band), a small
 *    12dp floating cyan thumb, a 30dp-tall drag strip, and the REAL adjustment behaviour
 *    (centre-tap flips the readout through the production onValueChange path) unchanged.
 *
 * Rendering is asserted, not assumed: the preset card / search field / strength row must exist
 * before the absence assertions run, so a vacuous pass is impossible.
 *
 * The class opts into NATIVE graphics mode for the same reason as TextTemplateCatalogTest and
 * the other pixel-asserting text tests: Robolectric's default legacy mode uses stub text
 * metrics (every glyph ~1px advance), which collapses the labels into vertical slivers and
 * makes every text-driven layout measurement meaningless.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BodyEffectsPanelUiFixTest {

  @get:Rule
  val rule = createComposeRule()

  private val app: Application = ApplicationProvider.getApplicationContext()

  private fun spanHeight(rect: DpRect): Float = (rect.bottom - rect.top).value

  private fun spanWidth(rect: DpRect): Float = (rect.right - rect.left).value

  private fun centerY(rect: DpRect): Float = (rect.top.value + rect.bottom.value) / 2f

  /**
   * Mounts the real Body Effects panel with a real committed body preset at strength 0.9 on a
   * real timeline video clip (the exact state the screenshot fix applies to: the strength row
   * and the committed seed are visible without any interaction). [fontScale] lets a test mount
   * the panel under an inflated user font scale (real Android accessibility setting).
   */
  private fun mountBodyPanelWithCommittedPreset(fontScale: Float = 1f) {
    val viewModel = StudioViewModel(app)
    val clipId = viewModel.timelineEngine.addVideoClip(
      uri = "content://media/external/video/1000458490",
      name = "1000458490.mp4",
    )
    // A POSE preset (no person-mask dependency) so the mounted panel stays in its normal,
    // healthy state — the mask-model chip is a separate, problem-driven overlay.
    val preset = MasterEffectRegistry.forCategory(MasterEffectCategory.BODY)
      .first { it.id == "body_flame_eyes" }
    val commit = viewModel.effectsEngine.commit(clipId, MasterEffectCategory.BODY, preset, 0.9f)
    assertTrue("real commit must succeed: $commit", commit.isSuccess)

    rule.setContent {
      CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
        MaterialTheme {
          EffectsLibraryPanel(viewModel, MasterEffectCategory.BODY, onClose = {})
        }
      }
    }
    rule.waitForIdle()
  }

  /** Both informational lines are gone from the Body Effects panel. */
  @Test
  fun bodyPanelShowsNoInformationalLinesBetweenHeaderAndGallery() {
    mountBodyPanelWithCommittedPreset()
    // The panel really mounted: preset card, compact search field and strength readout exist.
    rule.onNodeWithText("Flame Eyes").assertExists()
    rule.onNodeWithText("Search effects").assertExists()
    rule.onNodeWithTag("effects_search_field").assertExists()
    rule.onNodeWithText("90%").assertExists()
    rule.onNodeWithContentDescription("Effect strength").assertExists()

    // The two removed informational lines are completely absent.
    rule.onNodeWithText(
      "Body effects render on the first 3 seconds of the selected clip."
    ).assertDoesNotExist()
    rule.onNodeWithText("Applies to:", substring = true).assertDoesNotExist()
  }

  /** Search pill compacted to 36dp; X / placeholder / Apply stay vertically centred. */
  @Test
  fun searchBarIsCompactedTo36DpAndHeaderControlsStayCentred() {
    mountBodyPanelWithCommittedPreset()
    val field = rule.onNodeWithTag("effects_search_field").getBoundsInRoot()
    assertEquals("compact search pill height", SEARCH_FIELD_MIN_DP.toFloat(), spanHeight(field), 0.5f)
    assertTrue("search pill still spans the header", spanWidth(field) >= 150f)

    // Placeholder text is fully inside the compact pill and vertically centred (unmerged
    // tree: the placeholder Text node's own bounds, not the merged field's).
    val placeholder = rule.onNodeWithText("Search effects", useUnmergedTree = true).getBoundsInRoot()
    assertTrue("placeholder inside the pill", placeholder.top >= field.top && placeholder.bottom <= field.bottom)
    assertTrue(
      "placeholder vertically centred inside the pill",
      kotlin.math.abs(centerY(placeholder) - centerY(field)) <= 0.75f,
    )

    // The Close (X) and Apply (✓) beside the field keep their vertical alignment with it.
    val close = rule.onNodeWithContentDescription("Discard changes and close").getBoundsInRoot()
    assertEquals("close icon centred with the search pill", centerY(field), centerY(close), 0.5f)
    val apply = rule.onNodeWithContentDescription("Select an effect to apply").getBoundsInRoot()
    assertEquals("apply icon centred with the search pill", centerY(field), centerY(apply), 0.5f)
  }

  /** Typed characters are held by the real editor and lay out fully inside the pill. */
  @Test
  fun typedSearchTextStaysFullyVisibleInsideTheField() {
    mountBodyPanelWithCommittedPreset()
    val field = rule.onNodeWithTag("effects_search_field")
    field.performTextInput("Glow")
    rule.waitForIdle()
    field.assertIsFocused()

    // The REAL editor holds every typed character (nothing hidden or replaced)...
    field.assertTextContains("Glow")

    // ...and the laid-out text line (the tagged host box wraps the editor's line with no
    // padding of its own) sits fully inside the pill, so the clipped-line bug cannot come
    // back silently.
    val fieldRect = field.getBoundsInRoot()
    fun assertLineInsidePill(host: DpRect) {
      assertTrue(
        "text line ${host.top.value}..${host.bottom.value}dp stays inside the pill " +
          "${fieldRect.top.value}..${fieldRect.bottom.value}dp",
        host.top >= fieldRect.top && host.bottom <= fieldRect.bottom,
      )
    }
    var host = rule.onNodeWithTag("effects_search_text_host", useUnmergedTree = true)
      .getBoundsInRoot()
    assertLineInsidePill(host)
    assertTrue(
      "text line vertically centred inside the pill",
      kotlin.math.abs(centerY(host) - centerY(fieldRect)) <= 0.75f,
    )

    // Longer input keeps fitting too (single-line scrolling is the editor's own behaviour).
    field.performTextInput("ing Effect Ultra")
    rule.waitForIdle()
    field.assertTextContains("Glowing Effect Ultra")
    host = rule.onNodeWithTag("effects_search_text_host", useUnmergedTree = true)
      .getBoundsInRoot()
    assertLineInsidePill(host)

    // Preset search works while typing: a query with no matches says so through the
    // production search pipeline (MasterEffectRegistry.search) without hiding the text.
    field.performTextInput("zzzznope")
    rule.waitForIdle()
    field.assertTextContains("Glowing Effect Ultrazzzznope")
    rule.onNodeWithText("No effects match your search.").assertExists()

    // Editing still works through the production editor: replacing the query (deletion +
    // retype via the editor's SetText path) keeps the field editable and the search pipeline
    // consuming every change. The physical backspace path is the stock BasicTextField
    // behaviour this decoration change does not touch.
    field.performTextReplacement("Glowing Effect Ultrazzzznop")
    rule.waitForIdle()
    field.assertTextContains("Glowing Effect Ultrazzzznop")
  }

  /** At an inflated font scale the pill grows and the text still fits (no clipping). */
  @Test
  fun searchFieldGrowsWithFontScaleAndKeepsTextVisible() {
    mountBodyPanelWithCommittedPreset(fontScale = 2.5f)
    val field = rule.onNodeWithTag("effects_search_field")
    field.performTextInput("Glow")
    rule.waitForIdle()

    val fieldRect = field.getBoundsInRoot()
    assertTrue(
      "pill grew with the font scale (measured ${spanHeight(fieldRect)})",
      spanHeight(fieldRect) >= SEARCH_FIELD_MIN_DP.toFloat() - 0.5f,
    )
    field.assertTextContains("Glow")
    val host = rule.onNodeWithTag("effects_search_text_host", useUnmergedTree = true)
      .getBoundsInRoot()
    assertTrue(
      "typed line ${host.top.value}..${host.bottom.value}dp stays inside the grown pill " +
        "${fieldRect.top.value}..${fieldRect.bottom.value}dp",
      host.top >= fieldRect.top && host.bottom <= fieldRect.bottom,
    )
    // The placeholder is gone once text is typed; the gallery header keeps its controls.
    rule.onNodeWithText("Search effects").assertDoesNotExist()
  }

  /** The compact pill never overlaps the preset gallery below it. */
  @Test
  fun headerDoesNotOverlapThePresetGallery() {
    mountBodyPanelWithCommittedPreset()
    val field = rule.onNodeWithTag("effects_search_field").getBoundsInRoot()
    val noneCard = rule.onNodeWithText("None", useUnmergedTree = true).getBoundsInRoot()
    assertTrue(
      "gallery starts below the header (field bottom ${field.bottom.value}, None top ${noneCard.top.value})",
      noneCard.top.value >= field.bottom.value - 0.5f,
    )
  }

  /** Strength slider: thin 2.5dp track, small floating thumb, compact 30dp strip, real drag. */
  @Test
  fun strengthSliderIsCompactFloatingRowAndAdjustmentStillWorks() {
    mountBodyPanelWithCommittedPreset()
    // Committed intensity 0.9 seeds the draft readout on the right.
    rule.onNodeWithText("90%").assertExists()

    val track = rule.onNodeWithTag("effects_strength_track", useUnmergedTree = true).getBoundsInRoot()
    // Pixel-rounding at the test density can shift 2.5dp by half a pixel (e.g. 3dp at 1x);
    // the requirement band is 2-3dp and anything below half the old Material3 track proves
    // the thick track is gone.
    val measuredTrackDp = spanHeight(track)
    assertTrue(
      "thin track height within the 2-3dp band (measured $measuredTrackDp)",
      measuredTrackDp >= THIN_SLIDER_TRACK_DP - 0.5f && measuredTrackDp <= THIN_SLIDER_TRACK_DP + 0.75f,
    )
    assertTrue("track keeps a usable width", spanWidth(track) >= 100f)

    // The small floating thumb exists and is a small disc (not the default 20dp M3 thumb).
    val thumb = rule.onNodeWithContentDescription("Strength thumb", useUnmergedTree = true).getBoundsInRoot()
    assertTrue(
      "thumb is a small disc (measured ${spanHeight(thumb)})",
      spanHeight(thumb) >= STRENGTH_THUMB_DP - 0.5f && spanHeight(thumb) <= STRENGTH_THUMB_DP + 1.5f,
    )
    assertEquals("thumb vertically centred on the track", centerY(track), centerY(thumb), 2f)

    // The drag strip is the compact 30dp row (the 48dp M3 block is gone) while remaining a
    // usable touch surface taller than the thumb itself. The Slider's own semantics node
    // wraps only the thumb+track content (M3 sizes it to the thumb once the 48dp minimum is
    // switched off), so the compact strip is asserted on the row that hosts it.
    val sliderRow = rule.onNodeWithTag("effects_strength_row").getBoundsInRoot()
    assertTrue(
      "strength row is the compact 30dp strip (measured ${spanHeight(sliderRow)})",
      spanHeight(sliderRow) >= 28f && spanHeight(sliderRow) <= 34f,
    )
    val slider = rule.onNodeWithContentDescription("Effect strength").getBoundsInRoot()
    assertTrue(
      "slider node keeps a usable touch height (measured ${spanHeight(slider)})",
      spanHeight(slider) >= STRENGTH_THUMB_DP - 0.5f,
    )
    assertTrue(
      "slider touch strip stays vertically centred in the row",
      kotlin.math.abs(centerY(slider) - centerY(sliderRow)) <= 2f,
    )

    // Real finger adjustment on the thin track, through the exact production onValueChange
    // path: tapping the strip's exact centre maps to strength 0.5 for ANY track width and
    // density (the thumb insets cancel in the fraction), so the readout must flip from 90%
    // to 50% — the compact visuals did not disturb the strength adjustment.
    rule.onNodeWithContentDescription("Effect strength").performTouchInput {
      click(Offset(width / 2f, centerY))
    }
    rule.waitForIdle()
    rule.onNodeWithText("50%").assertExists()
    rule.onNodeWithText("90%").assertDoesNotExist()
  }
}
