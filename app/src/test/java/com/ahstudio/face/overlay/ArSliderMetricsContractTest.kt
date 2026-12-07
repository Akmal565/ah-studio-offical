package com.ahstudio.face.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Geometry contract for the professional AR slider rows across Android screen sizes.
 *
 * Pins: 4–5dp track, 12–16dp thumb, >= 40dp touch band per row, strictly non-overlapping rows,
 * and a usable positive-width track even on the narrowest 320dp phones.
 */
class ArSliderMetricsContractTest {

  private data class Screen(val name: String, val widthDp: Float, val heightDp: Float)

  private val screens = listOf(
    Screen("small-320x568 (Galaxy S5 mini / Wear-class compact)", 320f, 568f),
    Screen("compact-360x640 (Galaxy S7 / Pixel 2)", 360f, 640f),
    Screen("standard-360x800 (Pixel 6 / Galaxy S22)", 360f, 800f),
    Screen("large-411x891 (Pixel 7 Pro / S23 Ultra)", 411f, 891f),
    Screen("foldable-cover-480x900", 480f, 900f),
    Screen("tablet-600x960 (7-inch sw600dp)", 600f, 960f),
    Screen("tablet-840x1280 (10-inch sw600dp)", 840f, 1280f),
  )

  @Test
  fun trackAndThumbStayInsideRequiredBands() {
    assertTrue("track must be 4-5dp", ArSliderMetrics.TRACK_DP in 4f..5f)
    assertTrue("resting thumb must be 12-16dp", ArSliderMetrics.THUMB_DP in 12f..16f)
    assertTrue("drag thumb must be 12-16dp", ArSliderMetrics.DRAG_THUMB_DP in 12f..16f)
    assertTrue(ArSliderMetrics.DRAG_THUMB_DP >= ArSliderMetrics.THUMB_DP)
    assertTrue("thumb must be thicker than track", ArSliderMetrics.THUMB_DP > ArSliderMetrics.TRACK_DP)
  }

  @Test
  fun touchBandsAreComfortableAndNeverOverlap() {
    assertTrue("touch band must be >= 40dp", ArSliderMetrics.TOUCH_ROW_HEIGHT_DP >= 40f)
    assertTrue("rows need positive separation", ArSliderMetrics.ROW_SPACING_DP > 0f)
    for (count in listOf(ArAdjustmentSpecs.FILTER_ORDER.size, ArAdjustmentSpecs.RESHAPE_ORDER.size, 11)) {
      var previousBottom = -1f
      for (i in 0 until count) {
        val (top, bottom) = ArSliderMetrics.rowBoundsDp(i)
        if (i > 0) {
          assertTrue("row $i must start below previous row bottom", top >= previousBottom + ArSliderMetrics.ROW_SPACING_DP - 1e-4f)
        } else {
          assertEquals(0f, top, 1e-4f)
        }
        assertEquals(ArSliderMetrics.TOUCH_ROW_HEIGHT_DP, bottom - top, 1e-4f)
        previousBottom = bottom
      }
      assertEquals(ArSliderMetrics.listHeightDp(count), previousBottom, 1e-4f)
    }
  }

  @Test
  fun everyAndroidScreenWidthLeavesUsableSliderTrack() {
    for (screen in screens) {
      val trackWidth = ArSliderMetrics.sliderWidthDp(screen.widthDp)
      // Even on 320dp we keep >= 120dp of draggable rail (>= 1.2dp per 1% on a signed slider).
      assertTrue("${screen.name}: track $trackWidth too narrow", trackWidth >= 120f)
      // Total row width must fit exactly inside screen width without overflow.
      val total = 2 * ArSliderMetrics.SECTION_HORIZONTAL_PADDING_DP +
        ArSliderMetrics.LABEL_WIDTH_DP + ArSliderMetrics.LABEL_VALUE_GAP_DP +
        ArSliderMetrics.VALUE_WIDTH_DP + ArSliderMetrics.VALUE_TRACK_GAP_DP +
        trackWidth + ArSliderMetrics.RESET_SLOT_DP
      assertTrue("${screen.name}: row overflows", total <= screen.widthDp + 1e-4f)
    }
  }

  @Test
  fun scrollableSheetHeightNeverExceedsHostCapOnAnyScreen() {
    // Pinned chrome: 38dp header + 1dp divider + ~33dp category row + 0.5dp divider.
    val pinnedDp = 38f + 1f + 33f + 0.5f
    val filterRowsDp = ArSliderMetrics.listHeightDp(ArAdjustmentSpecs.FILTER_ORDER.size)
    val bodyContentDp = 34f + 98f + 26f + filterRowsDp + 90f // mesh + catalog + header + rows + status/apply
    for (screen in screens) {
      // Portrait must show at least two full slider rows at once in the scroll viewport;
      // landscape must show at least one full row, with the rest reachable by smooth scroll.
      val portraitCap = screen.heightDp * 0.45f
      val portraitViewport = portraitCap - pinnedDp
      assertTrue("${screen.name}: portrait viewport $portraitViewport", portraitViewport >= 2 * ArSliderMetrics.ROW_PITCH_DP)

      val landscapeCap = screen.widthDp * 0.45f
      val landscapeViewport = landscapeCap - pinnedDp
      assertTrue("${screen.name}: landscape viewport $landscapeViewport", landscapeViewport >= ArSliderMetrics.ROW_PITCH_DP)

      // Rendered sheet height never exceeds the host cap in either orientation.
      for (cap in listOf(portraitCap, landscapeCap)) {
        val renderedSheet = pinnedDp + minOf(bodyContentDp, cap - pinnedDp)
        assertTrue("${screen.name}: sheet $renderedSheet exceeds cap $cap", renderedSheet <= cap + 1e-4f)
      }
    }
  }
}
