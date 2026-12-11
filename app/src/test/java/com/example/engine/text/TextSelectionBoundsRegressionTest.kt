package com.example.engine.text

import android.graphics.Bitmap
import com.example.domain.model.TextClip
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
// This suite asserts glyph metrics and bitmap pixels; Robolectric's legacy graphics shadows
// do not perform real text measurement or rasterization. Match the other rendering tests.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextSelectionBoundsRegressionTest {
  private val context get() = RuntimeEnvironment.getApplication()
  private val viewportWidth = 720
  private val viewportHeight = 480

  @Test
  fun fontSizeChangesRecalculateBoundsAndKeepRenderedGlyphsInsideSelection() {
    val base = TextClip(text = "Boundary follows rendered text", fontSizeSp = 30f)
    val small = bounds(base)
    val largeClip = base.copy(fontSizeSp = 72f)
    val large = bounds(largeClip)

    assertTrue("larger font must expand width", large.widthPx > small.widthPx * 1.8f)
    assertTrue("larger font must expand height", large.heightPx > small.heightPx * 1.8f)
    assertRenderedPixelsFit(largeClip, large)
  }

  @Test
  fun clipScaleAndMeasuredSelectionDimensionsMatchRenderedScale() {
    val base = TextClip(text = "Scaling stays synchronized", fontSizeSp = 42f, scale = 1f)
    val normal = bounds(base)
    val scaledClip = base.copy(scale = 2.25f)
    val scaled = bounds(scaledClip)

    // TextLayerRenderer applies scale to paint metrics and to the layout canvas. The layout's
    // renderer-defined inset/metric rounding prevents a perfectly exact ratio, but bounds must
    // grow at the same squared rate as those rendered dimensions.
    val widthScaleRatio = scaled.widthPx / normal.widthPx
    val heightScaleRatio = scaled.heightPx / normal.heightPx
    assertTrue("selection width should follow rendered scaling", widthScaleRatio in 4.5f..5.8f)
    assertTrue("selection height should follow rendered scaling", heightScaleRatio in 4.5f..5.8f)
    assertRenderedPixelsFit(scaledClip, scaled)
  }

  @Test
  fun selectionBoundsFollowDifferentTextLengths() {
    val shortClip = TextClip(text = "Hi", fontSizeSp = 48f)
    val longClip = shortClip.copy(text = "A much longer title with multiple words")

    val shortBounds = bounds(shortClip)
    val longBounds = bounds(longClip)
    assertTrue("longer text must expand the measured layout width", longBounds.widthPx > shortBounds.widthPx * 2f)
    assertRenderedPixelsFit(shortClip, shortBounds)
    assertRenderedPixelsFit(longClip, longBounds)
  }

  private fun bounds(clip: TextClip): RenderedTextBounds = TextLayerRenderer.measureTextBounds(
    clip = clip,
    currentPosMs = clip.timelineStartMs,
    width = viewportWidth,
    height = viewportHeight,
    context = context
  )

  private fun assertRenderedPixelsFit(clip: TextClip, measured: RenderedTextBounds) {
    val bitmap = TextLayerRenderer.renderToBitmap(
      clip = clip,
      currentPosMs = clip.timelineStartMs,
      width = viewportWidth,
      height = viewportHeight,
      context = context
    )
    try {
      var left = bitmap.width
      var top = bitmap.height
      var right = -1
      var bottom = -1
      for (y in 0 until bitmap.height) {
        for (x in 0 until bitmap.width) {
          if ((bitmap.getPixel(x, y) ushr 24) > 0) {
            left = minOf(left, x)
            top = minOf(top, y)
            right = maxOf(right, x)
            bottom = maxOf(bottom, y)
          }
        }
      }
      assertTrue("test text should render pixels", right >= left && bottom >= top)
      val horizontalAllowance = measured.widthPx / 2f + 1f
      val verticalAllowance = measured.heightPx / 2f + 1f
      assertTrue("rendered left edge escaped selection", left >= measured.centerXPx - horizontalAllowance)
      assertTrue("rendered right edge escaped selection", right + 1f <= measured.centerXPx + horizontalAllowance)
      assertTrue("rendered top edge escaped selection", top >= measured.centerYPx - verticalAllowance)
      assertTrue("rendered bottom edge escaped selection", bottom + 1f <= measured.centerYPx + verticalAllowance)
    } finally {
      bitmap.recycle()
    }
  }
}
