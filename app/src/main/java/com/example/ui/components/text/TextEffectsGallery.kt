package com.example.ui.components.text

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.domain.model.TextClip
import com.example.engine.text.TextLayerRenderer
import com.example.engine.text.effects.TextEffectCatalog
import com.example.ui.theme.PresetCard
// DP-13: selection accents moved into the central studio palette; the cyan family is kept
// separate from TextTemplateGrid's green family because the two looks are intentional.
import com.example.ui.theme.TextEffectsSelectedBorder
import com.example.ui.theme.TextEffectsSelectedGlow

private val CardBg = Color(0xFF0E1B2E)
private val CardBorder = Color(0xFF24324A)
private val ThumbBg = Color(0xFF05070A)
private const val GALLERY_COLUMNS = 4

/**
 * Text Tools -> Add Text -> **Effects**: CapCut-style four-column gallery of the 30
 * professional text-effect presets from [TextEffectCatalog], in the exact mandated order
 * with the None card first.
 *
 * Every thumbnail is the REAL renderer output: the card draws "ABC" through
 * [TextLayerRenderer.drawTemplatePreview] - the identical [TextLayerRenderer] path the
 * video preview and the exporter use - so each card shows the true fire / neon / metal /
 * material / glitch appearance of its preset. Thumbnails are cached per (preset, size), so
 * scrolling never regenerates them, the grid never flickers and no card is ever blank.
 *
 * Tapping a card stores the preset id on [TextClip.effectStyle] (single source of truth for
 * preview, save/reopen and export). Switching presets overwrites the same field - no
 * duplicate layers, no duplicated timeline tracks - and `None` clears the effect while all
 * other clip properties stay untouched.
 */
@Composable
internal fun TextEffectsGalleryView(
  currentClip: TextClip?,
  onUpdateClip: (TextClip) -> Unit,
  onEnsureClip: () -> TextClip,
  modifier: Modifier = Modifier
) {
  val selectedId = currentClip?.effectStyle
    ?.takeIf { TextEffectCatalog.isTextEffect(it) }
    ?: TextEffectCatalog.NONE_ID

  Column(modifier = modifier.fillMaxSize().testTag("effects_gallery")) {
    if (currentClip == null) {
      Text(
        "Type text or tap a preset below - the clip is created at the playhead automatically.",
        color = Color(0xFF94A3B8),
        fontSize = 11.sp,
        modifier = Modifier.padding(bottom = 4.dp)
      )
    }
    LazyVerticalGrid(
      columns = GridCells.Fixed(GALLERY_COLUMNS),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
      contentPadding = PaddingValues(top = 2.dp, bottom = 8.dp),
      modifier = Modifier.fillMaxWidth().testTag("effects_gallery_grid")
    ) {
      items(TextEffectCatalog.PRESETS, key = { it.id }) { preset ->
        TextEffectCard(
          preset = preset,
          selected = selectedId == preset.id,
          onClick = {
            val clip = currentClip ?: onEnsureClip()
            onUpdateClip(clip.copy(effectStyle = preset.id))
          }
        )
      }
    }
  }
}

@Composable
private fun TextEffectCard(
  preset: TextEffectCatalog.Preset,
  selected: Boolean,
  onClick: () -> Unit
) {
  val context = LocalContext.current
  PresetCard(
    isSelected = selected,
    onClick = onClick,
    modifier = Modifier.fillMaxWidth(),
    radius = 8.dp,
    background = CardBg,
    borderColor = CardBorder,
    selectedBorderColor = TextEffectsSelectedBorder,
    borderWidth = 1.dp,
    selectedBorderWidth = 2.dp,
    tag = "effects_card_${preset.id}",
    contentModifier = Modifier.padding(4.dp),
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .aspectRatio(1f)
        .clip(RoundedCornerShape(6.dp))
        .background(ThumbBg)
    ) {
      Canvas(modifier = Modifier.fillMaxSize().testTag("effects_thumb_${preset.id}")) {
        val w = size.width.toInt().coerceAtLeast(1)
        val h = size.height.toInt().coerceAtLeast(1)
        val bmp = TextEffectThumbnails.thumbnail(preset.id, w, h, context)
        drawIntoCanvas { composeCanvas ->
          composeCanvas.nativeCanvas.drawBitmap(bmp, null, android.graphics.Rect(0, 0, w, h), null)
        }
      }
      if (selected) {
        Box(
          Modifier
            .align(Alignment.TopEnd)
            .padding(3.dp)
            .size(6.dp)
            .clip(CircleShape)
            .background(TextEffectsSelectedGlow)
        )
      }
    }
    Text(
      text = preset.label,
      color = if (selected) TextEffectsSelectedGlow else Color(0xFFCBD5E1),
      fontSize = 9.sp,
      fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      textAlign = TextAlign.Center,
      modifier = Modifier.padding(top = 3.dp, bottom = 1.dp)
    )
  }
}

/**
 * Process-wide thumbnail cache. One square bitmap per (preset, pixel size), rendered through
 * the real [TextLayerRenderer] pipeline on first use and reused for the lifetime of the
 * process - scrolling the gallery, reopening the panel and previewing the same preset are
 * all cache hits. The specimen clip uses the gallery sample text "ABC" ONLY for rendering;
 * applying a preset never changes the user's own text.
 */
private object TextEffectThumbnails {
  private const val MAX_DIM = 320
  private val cache = object : LruCache<String, Bitmap>(48) {
    override fun sizeOf(key: String, value: Bitmap): Int = 1
  }

  fun thumbnail(effectId: String, w: Int, h: Int, context: Context): Bitmap {
    val cappedW = w.coerceAtMost(MAX_DIM)
    val cappedH = h.coerceAtMost(MAX_DIM)
    val key = "$effectId-${cappedW}x$cappedH"
    cache.get(key)?.let { return it }
    val bmp = Bitmap.createBitmap(cappedW, cappedH, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    canvas.drawColor(0xFF05070A.toInt())
    TextLayerRenderer.drawTemplatePreview(
      canvas = canvas,
      clip = specimen(effectId),
      previewLoopMs = 0L,
      width = cappedW,
      height = cappedH,
      context = context
    )
    cache.put(key, bmp)
    return bmp
  }

  private fun specimen(effectId: String): TextClip = TextClip(
    id = "txe-thumb-$effectId",
    text = "ABC",
    timelineStartMs = 0L,
    durationMs = 3000L,
    fontWeight = 900,
    alignment = "Center",
    effectStyle = effectId,
    textColor = 0xFFFFFFFF,
    animationType = "None",
    animationIn = "None",
    animationOut = "None",
    opacity = 1f,
    scale = 1f
  )
}
