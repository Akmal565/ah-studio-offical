package com.example.ui.components.effects

import android.widget.Toast
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.AllInclusive
import androidx.compose.material.icons.filled.Architecture
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.BlurLinear
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Colorize
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Flare
import androidx.compose.material.icons.filled.Gesture
import androidx.compose.material.icons.filled.Grain
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Highlight
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MovieFilter
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Approval
import androidx.compose.material.icons.filled.FilterVintage
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.filled.TrackChanges
import androidx.compose.material.icons.filled.Transform
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.filled.VideoSettings
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material.icons.filled.WbTwilight
import androidx.compose.material.icons.filled.Whatshot
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentEnforcement
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.engine.ai.cutout.CutoutStatus
import com.example.engine.ai.cutout.SegmentationAvailability
import com.example.engine.ai.cutout.SubjectCutoutRegistry
import com.example.engine.effects.master.MasterEffectCategory
import com.example.engine.effects.master.MasterEffectDefinition
import com.example.engine.effects.master.MasterEffectRegistry
import com.example.ui.EditorToolbarTab
import com.example.ui.StudioViewModel
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import android.graphics.Bitmap
import android.graphics.BitmapFactory

// -------------------------------------------------------------------------------------------
// Green + blue theme shared by every Effects surface (matches the editor's dark panels).
// -------------------------------------------------------------------------------------------
private val EffectsBgTop = Color(0xFF0A2B27)
private val EffectsBgBottom = Color(0xFF0F263B)
private val EffectsBorder = Color(0xFF164746)
private val EffectsGreen = Color(0xFF10B981)
private val EffectsBlue = Color(0xFF00B4D8)
private val EffectsCardBg = Color(0xFF0E232B)
private val EffectsCardSelectedBg = Color(0xFF133640)

private val effectsPanelBackground = Brush.verticalGradient(listOf(EffectsBgTop, EffectsBgBottom))
private val selectionGradient = Brush.horizontalGradient(listOf(EffectsGreen, EffectsBlue))

/** Near-opaque variant of the panel gradient — the floating status chip's backdrop. */
private val statusChipBackground = Brush.verticalGradient(
  listOf(EffectsBgTop.copy(alpha = 0.94f), EffectsBgBottom.copy(alpha = 0.94f))
)

private fun toast(context: android.content.Context, message: String) {
  Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

// -------------------------------------------------------------------------------------------
// 1. CATEGORY NAVIGATION — exactly four categories, one horizontal row.
// -------------------------------------------------------------------------------------------

private data class CategoryEntry(val category: MasterEffectCategory, val icon: ImageVector, val tab: EditorToolbarTab)

private val CATEGORY_ENTRIES = listOf(
  CategoryEntry(MasterEffectCategory.VIDEO, Icons.Default.Movie, EditorToolbarTab.EFFECTS_VIDEO),
  CategoryEntry(MasterEffectCategory.BODY, Icons.Default.Accessibility, EditorToolbarTab.EFFECTS_BODY),
  CategoryEntry(MasterEffectCategory.PHOTO, Icons.Default.Photo, EditorToolbarTab.EFFECTS_PHOTO),
  CategoryEntry(MasterEffectCategory.AI, Icons.Default.AutoAwesome, EditorToolbarTab.EFFECTS_AI)
)

/**
 * The Effects category navigation panel. Tapping a category closes this panel and opens that
 * category's effects panel through the single [EditorToolbarTab] state machine, so only ONE
 * panel is ever open. No state is deleted: committed effects live in the project, drafts are
 * re-initialised when the category panel reopens.
 */
@Composable
fun EffectsCategoryNavPanel(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier,
  onClose: () -> Unit = { viewModel.setActiveToolbarTab(null) }
) {
  Column(
    modifier = modifier
      .fillMaxWidth()
      .background(effectsPanelBackground)
      .border(1.dp, EffectsBorder, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
      .padding(horizontal = 14.dp, vertical = 14.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      Text(
        "Effects",
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
        color = TextPrimary
      )
      Icon(
        Icons.Default.Close,
        contentDescription = "Close effects navigation",
        tint = TextSecondary,
        modifier = Modifier
          .size(22.dp)
          .clickable { onClose() }
      )
    }
    Spacer(Modifier.height(12.dp))
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      CATEGORY_ENTRIES.forEach { entry ->
        CategoryNavItem(entry) { viewModel.setActiveToolbarTab(entry.tab) }
      }
    }
  }
}

@Composable
private fun CategoryNavItem(entry: CategoryEntry, onClick: () -> Unit) {
  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = Modifier
      .width(86.dp)
      .clip(RoundedCornerShape(14.dp))
      .background(EffectsCardBg)
      .border(1.dp, EffectsBorder, RoundedCornerShape(14.dp))
      .clickable(onClick = onClick)
      .semantics { contentDescription = "Open ${entry.category.title} panel" }
      .padding(vertical = 12.dp)
  ) {
    Box(
      modifier = Modifier
        .size(42.dp)
        .clip(CircleShape)
        .background(
          Brush.linearGradient(
            listOf(EffectsGreen.copy(alpha = 0.22f), EffectsBlue.copy(alpha = 0.22f))
          )
        )
        .border(1.dp, EffectsGreen.copy(alpha = 0.45f), CircleShape),
      contentAlignment = Alignment.Center
    ) {
      Icon(entry.icon, contentDescription = null, tint = EffectsBlue, modifier = Modifier.size(22.dp))
    }
    Spacer(Modifier.height(7.dp))
    Text(
      entry.category.title,
      fontSize = 11.sp,
      color = TextPrimary,
      textAlign = TextAlign.Center,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
    )
  }
}

// -------------------------------------------------------------------------------------------
// 2. SHARED LIBRARY PANEL — used by all four categories.
// -------------------------------------------------------------------------------------------

/**
 * The shared Effects bottom sheet: X (discard + close) | search | checkmark (commit), a
 * four-column grid whose first card is always None, an intensity slider, and category-specific
 * honest states (AI backend setup, body-tracking hints, cutout progress).
 *
 * Draft semantics: tapping cards only changes local draft state. The checkmark commits
 * transactionally through [com.example.engine.effects.master.EffectsEngine]; the cross discards
 * the draft and closes. A failed commit leaves the previously committed state untouched and
 * reports the reason.
 */
@OptIn(ExperimentalMaterial3Api::class) // the Strength slider's custom track lambda (SliderState)
@Composable
fun EffectsLibraryPanel(
  viewModel: StudioViewModel,
  category: MasterEffectCategory,
  modifier: Modifier = Modifier,
  onClose: () -> Unit = { viewModel.setActiveToolbarTab(null) }
) {
  val context = LocalContext.current
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val selectedElement by viewModel.timelineEngine.selectedElement.collectAsState()
  val engine = viewModel.effectsEngine

  // One target descriptor per category. BODY may fall back to the main video only when nothing
  // is selected; an overlay, shape or sticker selection must never redirect an effect to an
  // unrelated main clip. VIDEO/PHOTO/AI retain their existing media-only target rules.
  val target = remember(timeline, selectedElement, category) {
    val mediaTarget = viewModel.mediaEffectLayerForSelection()
    when (category) {
      MasterEffectCategory.VIDEO -> mediaTarget
      MasterEffectCategory.PHOTO -> mediaTarget?.takeIf { !it.isVideo }
      MasterEffectCategory.BODY -> {
        if (selectedElement !is com.example.engine.SelectedTrackElement.None) {
          // An explicit audio/text/Effect row is not a license to retarget to the main video.
          viewModel.selectedEffectLayer()
        } else {
          // Nothing selected: fall back to the main track's own media — VIDEO FIRST, then a
          // photo (20-agent compositing audit: image-only projects can preview Body Effects on
          // their photo too; the old isVideo-only filter left those projects with no target).
          mediaTarget
            ?: timeline.videoClips.firstOrNull { it.isVideo }?.let {
              com.example.engine.effects.master.EffectLayerTarget.forVideoClip(it)
            }
            ?: timeline.videoClips.firstOrNull()?.let {
              com.example.engine.effects.master.EffectLayerTarget.forVideoClip(it)
            }
        }
      }
      MasterEffectCategory.AI -> mediaTarget
    }
  }
  val clipId = target?.id

  // Photo category requires an image clip; tell the truth when a video is selected instead.
  val photoTargetIsVideo = category == MasterEffectCategory.PHOTO &&
    viewModel.effectLayerForSelection()?.isVideo == true
  val timelineHasImage = remember(timeline) {
    (timeline.videoClips + timeline.overlayClips).any { !it.isVideo }
  }

  // Committed state (recomputed from the timeline) seeds the draft on clip/category change.
  val committed = remember(timeline, clipId, category) {
    clipId?.let { engine.committedDefinition(it, category) }
  }
  var draft by remember(clipId, category) { mutableStateOf(committed) }
  var draftIntensity by remember(clipId, category) {
    mutableFloatStateOf(
      if (clipId != null && committed != null) engine.committedIntensity(clipId, committed) else engine.defaultIntensity()
    )
  }
  var searchQuery by remember(category) { mutableStateOf("") }
  var draftColor by remember(clipId, category) {
    mutableStateOf(clipId?.let { id -> committed?.let { c -> engine.committedColor(id, c) } })
  }
  val dirty = run {
    val d = draft
    val intensityChanged = d != null && clipId != null && draftIntensity != engine.committedIntensity(clipId, d)
    val colorChanged = d != null && clipId != null && d.supportsColor &&
      draftColor != engine.committedColor(clipId, d)
    d != committed || intensityChanged || colorChanged
  }

  // Effects tap-preview: the panel owns the draft lifecycle — tap previews immediately through
  // the real engines (BODY via the draft registries the renderer reads, VIDEO/PHOTO via the
  // synthetic draft effect the preview compositor merges), X restores the committed look, the
  // checkmark commits, and leaving the panel ends the draft + the bounded ~3s auto playback.
  DisposableEffect(category) {
    onDispose {
      when (category) {
        MasterEffectCategory.BODY -> viewModel.cancelBodyDraft()
        MasterEffectCategory.VIDEO, MasterEffectCategory.PHOTO -> viewModel.cancelVideoEffectDraft()
        else -> Unit
      }
    }
  }
  val closePanel = {
    when (category) {
      MasterEffectCategory.BODY -> viewModel.cancelBodyDraft()
      MasterEffectCategory.VIDEO, MasterEffectCategory.PHOTO -> viewModel.cancelVideoEffectDraft()
      else -> Unit
    }
    onClose()
    Unit
  }

  val results = remember(category, searchQuery, target) {
    MasterEffectRegistry.search(category, searchQuery).filter { definition ->
      when {
        category != MasterEffectCategory.BODY || target == null -> true
        // A still photo remains unsupported (worksOnImage=false); raster layers use the
        // definition-specific mask/pose capabilities rather than a blanket media flag.
        target.isImage -> definition.worksOnImage
        else -> target.supportsBodyEffect(definition)
      }
    }
  }

  Column(
    modifier = modifier
      .fillMaxWidth()
      .background(effectsPanelBackground)
      .border(1.dp, EffectsBorder, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
  ) {
    // ---- Header: X | search | checkmark -----------------------------------------------------
    // Compact search pill (Body Effects panel UI fix, rev 2). The Material3 OutlinedTextField
    // used before enforced a 56dp-minimum internal content area; squeezing it into a fixed
    // 40dp box clipped the typed text and mis-positioned the caret, worse at larger font
    // scales. A plain BasicTextField has NO internal minimum: the pill wraps its content from
    // a 36dp floor and grows with the font scale, the placeholder and the typed text sit on
    // one genuinely centred line (includeFontPadding has no extra top/bottom inset here), the
    // caret is the field's own inline cursor, and normal typing / deleting / selection all
    // work through the production editor. The typed text is never hidden or replaced.
    var searchFocused by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 10.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Icon(
        Icons.Default.Close,
        contentDescription = "Discard changes and close",
        tint = TextSecondary,
        modifier = Modifier
          .size(24.dp)
          .clickable { closePanel() }
      )
      Spacer(Modifier.width(10.dp))
      val searchFieldBorder = if (searchFocused) EffectsBlue.copy(alpha = 0.6f) else EffectsBorder
      BasicTextField(
        value = searchQuery,
        onValueChange = { searchQuery = it },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
        cursorBrush = SolidColor(EffectsBlue),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = {
          keyboard?.hide()
          focusManager.clearFocus()
        }),
        modifier = Modifier
          .weight(1f)
          .heightIn(min = SEARCH_FIELD_MIN_DP.dp)
          .testTag("effects_search_field")
          .onFocusChanged { searchFocused = it.isFocused },
        decorationBox = { innerTextField ->
          // The pill IS the field's own decoration box: identical rounded shape and colours as
          // before, and the same heightIn floor as the field so the icon, placeholder, typed
          // text and caret all centre on one line at every font scale (the Row wraps content
          // when a larger line needs more room — nothing can clip).
          Row(
            modifier = Modifier
              .heightIn(min = SEARCH_FIELD_MIN_DP.dp)
              .border(1.dp, searchFieldBorder, RoundedCornerShape(20.dp))
              .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Icon(
              Icons.Default.Search,
              contentDescription = null,
              tint = TextSecondary,
              modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(8.dp))
            // Tagged so the regression test can prove the typed line itself (this box wraps
            // the editor's text line with no padding of its own) sits fully inside the pill.
            Box(
              Modifier
                .weight(1f)
                .testTag("effects_search_text_host")
            ) {
              if (searchQuery.isEmpty()) {
                Text(
                  "Search effects",
                  fontSize = 12.sp,
                  color = TextSecondary,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis
                )
              }
              innerTextField()
            }
          }
        }
      )
      Spacer(Modifier.width(10.dp))
      val commitEnabled = dirty && clipId != null && !photoTargetIsVideo
      Icon(
        Icons.Default.Check,
        contentDescription = if (commitEnabled) "Apply selected effect" else "Select an effect to apply",
        tint = if (commitEnabled) EffectsGreen else EffectsGreen.copy(alpha = 0.35f),
        modifier = Modifier
          .size(26.dp)
          .clickable(enabled = commitEnabled) {
            val id = clipId ?: return@clickable
            val result = engine.commit(id, category, draft, draftIntensity, draftColor)
            result.onSuccess { message ->
              // Honest commit: a body MASK preset commits even when the person model is
              // currently unavailable (the effect exports once segmentation works) — but the
              // toast must say so instead of claiming a visual result that cannot exist yet.
              val committedBodyMask = category == MasterEffectCategory.BODY &&
                draft?.maskMode != null && (
                  com.example.engine.ai.cutout.SubjectMaskWorker.availability.value
                    is com.example.engine.ai.cutout.SegmentationAvailability.Unavailable ||
                  SubjectCutoutRegistry.status.value == CutoutStatus.UNAVAILABLE
                  )
              // A hidden EFFECT lane silently disables EVERY committed effect in preview AND
              // export (TimelineEvaluator drops activeEffects) while the commit itself
              // "succeeds" — the committed card stays selected with zero indication why
              // nothing renders. Say it at the moment the user commits.
              val effectLaneHidden = timeline.trackSettings[
                com.example.domain.model.TrackType.EFFECT
              ]?.isHidden == true
              val warning = buildList {
                if (committedBodyMask) add("the person mask is unavailable right now, so the " +
                  "preview stays unchanged until segmentation works")
                if (effectLaneHidden) add("the Effects lane is HIDDEN in the Layers drawer, so " +
                  "the effect renders nowhere until you unhide it")
              }
              if (warning.isNotEmpty()) {
                toast(context, "$message — but ${warning.joinToString(" and ")}.")
              } else {
                toast(context, message)
              }
              when (category) {
                MasterEffectCategory.BODY -> {
                  viewModel.cancelBodyDraft()
                  // The tap preview plays exactly the committed window and pauses at its
                  // half-open END, so the playhead sat outside the effect: pressing play
                  // showed the raw clip and the commit looked like a no-op. Land the
                  // playhead on the window start so the committed preset is what the user
                  // sees first.
                  viewModel.revealCommittedBodyEffect(id)
                }
                MasterEffectCategory.VIDEO, MasterEffectCategory.PHOTO -> viewModel.cancelVideoEffectDraft()
                else -> Unit
              }
              viewModel.setActiveToolbarTab(null) // preview updates from the committed timeline
            }.onFailure { error ->
              toast(context, error.message ?: "Could not apply the effect")
            }
          }
      )
    }

    // ---- Target / availability states -------------------------------------------------------
    val unsupportedBodyTarget = category == MasterEffectCategory.BODY &&
      target != null && !target.supportsBodyClipEffect
    val canBrowse = when {
      unsupportedBodyTarget -> false
      clipId == null && category == MasterEffectCategory.PHOTO && !timelineHasImage -> false
      clipId == null -> false
      else -> true
    }

    if (!canBrowse) {
      EmptyTargetMessage(
        category,
        timelineHasImage,
        Modifier.weight(1f),
        bodyTargetUnsupported = unsupportedBodyTarget,
        photoTargetIsVideo = photoTargetIsVideo,
      )
      return@Column
    }

    // Contextual status line — only rendered when it is actually relevant (e.g. the selected
    // Body Effect needs the person mask and segmentation is unavailable). The gallery itself
    // stays clean: no instructional paragraphs, no always-on model warnings.
    //
    // Panel-stability contract: content whose HEIGHT can change while the panel is open
    // (per-selection messages, async probes, model status) must NOT sit between the header and
    // the gallery — this panel is a wrapContentHeight sheet whose grid owns the leftover space,
    // so a row appearing here resizes the grid and shifts every card (the reported "panel
    // shakes/flickers when an effect is selected"). Stable one-liners stay inline; everything
    // that toggles renders as an overlay pinned over the grid's top edge instead.
    CategoryStatusBlock(viewModel, category, draft, Modifier.padding(horizontal = 14.dp, vertical = 2.dp))

    // ---- Four-column gallery, None always first --------------------------------------------
    // Live-rendered thumbnails: one representative source frame per (clip, window) is resolved
    // once, and every preset card renders its REAL effect on that frame through the thumbnail
    // pipeline (background worker + disk cache; scrolling never blocks).
    val thumbState by EffectThumbnailController.thumbs.collectAsState()
    val thumbnailSourceKey = EffectThumbnailController.layerSourceKeyFor(target)
    LaunchedEffect(category, clipId, timeline, results) {
      val source = EffectThumbnailController.resolveLayerSource(context, target)
      // Raster layers use the honest null-frame Failed fallback; never substitute another
      // layer's media or the bundled person picture for the selected shape/sticker.
      results.forEach { definition -> EffectThumbnailController.request(context, definition, source) }
    }
    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
      LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        // Tighter row gap + smaller top/bottom content padding (Body Effects panel UI fix,
        // rev 2): every row of preset cards gains 4dp and the grid gains the space freed by
        // the compact header and the floating strength row, so more cards are visible. Card
        // geometry (thumbnail size, label size, selection ring) is untouched.
        verticalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp),
        modifier = Modifier
          .fillMaxSize()
      ) {
      item(key = "none") {
        EffectCard(
          icon = Icons.Default.Block,
          label = "None",
          description = "Remove the ${category.title} effect from the selected clip",
          selected = draft == null,
          onClick = {
            draft = null
            draftColor = null
            draftIntensity = engine.defaultIntensity()
            when (category) {
              MasterEffectCategory.BODY -> viewModel.previewBodyNone(clipId)
              MasterEffectCategory.VIDEO, MasterEffectCategory.PHOTO -> viewModel.previewVideoNone(clipId)
              else -> Unit
            }
          }
        )
      }
      if (results.isEmpty() && searchQuery.isNotBlank()) {
        item(key = "no_results") {
          Text(
            "No effects match your search.",
            fontSize = 11.sp,
            color = TextSecondary,
            modifier = Modifier.padding(top = 18.dp)
          )
        }
      }
      items(items = results, key = { it.id }) { definition ->
        if (definition.isRouteOnly) {
          RouteCard(definition) {
            toast(context, definition.routeLabel ?: "Opening tracking")
            viewModel.setActiveToolbarTab(EditorToolbarTab.MOTION_TRACKING)
          }
        } else {
          EffectCard(
            icon = iconFor(definition),
            label = definition.displayName,
            description = "${definition.displayName}. ${definition.description} Rendered by ${definition.processor.label}.",
            selected = draft?.id == definition.id,
            thumbnailRes = thumbnailFor(definition),
            thumb = thumbState[definition.id]?.takeIf { it.sourceKey == thumbnailSourceKey },
            onClick = {
              draft = definition
              draftIntensity = if (clipId != null && definition.id == committed?.id) {
                engine.committedIntensity(clipId, definition)
              } else engine.panelDefaultIntensity(definition)
              draftColor = if (clipId != null) engine.committedColor(clipId, definition) else null
              // EVERY category tap-previews immediately (spec: no checkmark needed to preview):
              // the real engines render the drafted effect on the current frame, then a bounded
              // ~3-second preview plays so the animation is visible.
              viewModel.beginEffectTapPreview(definition, draftIntensity, draftColor, clipId)
            }
          )
        }
      }
    }

    // Volatile status content (per-selection messages, async probes, model state) floats over
    // the grid's top edge: appearing/disappearing never relayouts the gallery — the panel and
    // the cards keep their exact geometry while effects are selected and previews render.
    CategoryStatusOverlay(
      viewModel,
      category,
      draft,
      Modifier
        .align(Alignment.TopCenter)
        .fillMaxWidth()
        .padding(horizontal = 10.dp, vertical = 4.dp)
    )
    }

    // The AI cutout has no tunable strength. Body strength is sent to the same real
    // draft processor as the preset tap, without restarting the automatic preview on every tick.
    if (draft != null && category != MasterEffectCategory.AI) {
      // Compact floating strength row (Body Effects panel UI fix, rev 2): one lightweight
      // row — label left, thin 2.5dp line, small floating cyan thumb, live percentage right
      // — replacing the tall Material3 slider block. The M3 minimum-interactive-size box is
      // switched off only to remove the 48dp vertical block; the Slider keeps its full
      // 30dp-tall drag strip and its whole-width hit area, so dragging and tapping stay
      // accurate. VISUALS ONLY: the production onValueChange (real-time draft preview per
      // tick), the value mechanics and the percentage readout are untouched.
      CompositionLocalProvider(LocalMinimumInteractiveComponentEnforcement provides false) {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .testTag("effects_strength_row")
            .padding(horizontal = 14.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text("Strength", fontSize = 11.sp, color = TextSecondary)
          Slider(
            value = draftIntensity,
            onValueChange = { value ->
              draftIntensity = value.coerceIn(0f, 1f)
              when (category) {
                MasterEffectCategory.BODY ->
                  draft?.let { viewModel.previewBodyDraft(it, draftIntensity, draftColor, clipId) }
                MasterEffectCategory.VIDEO, MasterEffectCategory.PHOTO ->
                  // Live re-preview for Video/Photo drafts too (the audit's delayed-preview
                  // finding): the paused preview used to keep the tap-time intensity while the
                  // slider moved — the commit then applied a DIFFERENT strength than the user
                  // saw. The draft registry replaces the draft in place; cheap per tick.
                  if (draft?.effectType != null) {
                    viewModel.previewVideoEffectDraft(draft!!, draftIntensity, draftColor, clipId)
                  }
                else -> Unit
              }
            },
            colors = androidx.compose.material3.SliderDefaults.colors(
              thumbColor = EffectsBlue, activeTrackColor = EffectsGreen, inactiveTrackColor = EffectsBorder
            ),
            // Thin visual track (Body Effects panel UI fix): a rounded 2.5dp line replaces the
            // thick Material3 default track. The fill always follows [SliderState.value], so
            // the drawn state can never disagree with the applied strength.
            track = { sliderState ->
              ThinEffectSliderTrack(
                sliderState = sliderState,
                activeColor = EffectsGreen,
                inactiveColor = EffectsBorder,
                modifier = Modifier.testTag("effects_strength_track")
              )
            },
            // Small floating thumb: a 12dp cyan disc lifted off the line with a subtle shadow.
            thumb = {
              Box(
                modifier = Modifier
                  .size(STRENGTH_THUMB_DP.dp)
                  .shadow(2.dp, CircleShape)
                  .clip(CircleShape)
                  .background(EffectsBlue)
                  .border(1.dp, Color.Black.copy(alpha = 0.35f), CircleShape)
                  .semantics { contentDescription = "Strength thumb" }
              )
            },
            modifier = Modifier
              .weight(1f)
              .padding(horizontal = 8.dp)
              .height(30.dp)
              .semantics { contentDescription = "Effect strength" }
          )
          Text("${(draftIntensity * 100).toInt()}%", fontSize = 11.sp, color = TextPrimary)
        }
      }
    }

    // Colour swatches for effects that declare supportsColor (Glowing Double / Hand Drawn /
    // Electric Border): the engine path (commitColor -> EffectClip.colorArgb -> stage Params)
    // always existed, the panel just never exposed it. Picking a swatch re-runs the live tap
    // preview so the change is visible immediately; "Default" restores the engine colour.
    val swatchDraft = draft
    if (swatchDraft?.supportsColor == true && clipId != null) {
      val palette = listOf<Pair<Long?, String>>(
        null to "Default",
        0xFFFF3B30L to "Red",
        0xFFFF9500L to "Orange",
        0xFFFFD60AL to "Yellow",
        0xFF34C759L to "Green",
        0xFF32ADE6L to "Cyan",
        0xFFBF5AF2L to "Purple",
        0xFFFFFFFFL to "White"
      )
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 14.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
      ) {
        Text("Colour", fontSize = 11.sp, color = TextSecondary)
        palette.forEach { (argb, label) ->
          val selected = draftColor == argb
          Box(
            modifier = Modifier
              .size(22.dp)
              .clip(CircleShape)
              .background(argb?.let { Color(it) } ?: Color(0xFF3A4356))
              .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) EffectsGreen else EffectsBorder,
                shape = CircleShape
              )
              .clickable {
                draftColor = argb
                viewModel.beginEffectTapPreview(swatchDraft, draftIntensity, argb, clipId)
              }
              .semantics { contentDescription = "Effect colour $label" }
          )
        }
      }
    }
  }
}

/**
 * The Strength slider's custom thin track (Body Effects panel UI fix): one rounded 2.5dp line
 * — the inactive colour under the full width with the active [EffectsGreen] accent overdrawn on
 * top up to the slider's current fraction — replacing the thick Material3 default track.
 *
 * Pure visuals: the small floating cyan thumb, the interactive touch area and the value
 * mechanics are untouched, and the fill always follows [SliderState.value] so the drawn state
 * can never disagree with the applied strength.
 */
@OptIn(ExperimentalMaterial3Api::class)
internal fun thinSliderFillFraction(sliderState: SliderState): Float {
  val range = sliderState.valueRange
  if (range.endInclusive <= range.start) return 0f
  return ((sliderState.value - range.start) / (range.endInclusive - range.start)).coerceIn(0f, 1f)
}

/** Track thickness of the thin Strength slider line (dp) — kept as a constant for the UI test. */
internal const val THIN_SLIDER_TRACK_DP = 2.5f

/** Minimum height of the compact search pill (dp) — grows with the font scale, never clips. */
internal const val SEARCH_FIELD_MIN_DP = 36

/** Diameter of the small floating Strength thumb disc (dp). */
internal const val STRENGTH_THUMB_DP = 12

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ThinEffectSliderTrack(
  sliderState: SliderState,
  activeColor: Color,
  inactiveColor: Color,
  modifier: Modifier = Modifier
) {
  val fraction = thinSliderFillFraction(sliderState)
  Canvas(modifier.fillMaxWidth().height(THIN_SLIDER_TRACK_DP.dp)) {
    // Rounded caps extend by half the stroke width beyond the endpoints; inset both ends so
    // the drawn line exactly spans this track composable's bounds.
    val radius = size.height / 2f
    val startY = radius
    val start = Offset(radius, startY)
    val end = Offset(size.width - radius, startY)
    drawLine(inactiveColor, start, end, strokeWidth = size.height, cap = StrokeCap.Round)
    if (fraction > 0f) {
      drawLine(
        activeColor,
        start,
        Offset(start.x + (end.x - start.x) * fraction, startY),
        strokeWidth = size.height,
        cap = StrokeCap.Round
      )
    }
  }
}

/**
 * Honest per-category status, kept MINIMAL and contextual: the panel must read like a video
 * editor, not a debugging screen.
 *
 * This composable is the STABLE part only — content whose height never changes while the panel
 * is open stays inline between the header and the gallery. Everything that toggles with the
 * selection / async probe / model state renders through [CategoryStatusOverlay] instead, so the
 * gallery's geometry is independent of status churn (the panel-shake fix).
 */
@Composable
private fun CategoryStatusBlock(
  viewModel: StudioViewModel,
  category: MasterEffectCategory,
  drafted: MasterEffectDefinition?,
  modifier: Modifier = Modifier
) {
  when (category) {
    MasterEffectCategory.AI -> {
      // Honest setup state for everything cloud-based: no AI effect beyond the on-device
      // matting is registered, and none is claimed. Constant height — safe inline.
      Column(modifier = modifier) {
        Text(
          "Other AI effects need a configured backend — set one up in AI Suite.",
          fontSize = 10.sp,
          color = TextSecondary
        )
        OutlinedButton(
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.AI) },
          contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 2.dp),
          modifier = Modifier.padding(top = 4.dp)
        ) {
          Text("Open AI Suite", fontSize = 11.sp, color = EffectsBlue)
        }
      }
    }
    MasterEffectCategory.VIDEO -> {
      Text(
        "Applied on the selected clip's full duration; rendered identically in preview and export.",
        fontSize = 10.sp,
        color = TextSecondary,
        modifier = modifier
      )
    }
    MasterEffectCategory.PHOTO -> {
      Text(
        "Photo effects render on image clips with the same GPU stages used for video — the original photo is never modified.",
        fontSize = 10.sp,
        color = TextSecondary,
        modifier = modifier
      )
    }
    MasterEffectCategory.BODY -> {
      // Both informational lines ("Body effects render on the first 3 seconds of the selected
      // clip." and "Applies to: <clip>") were removed by the Body Effects panel UI fix: nothing
      // informational is rendered between the search header and the preset gallery. This branch
      // emits ZERO layout nodes, so the vertical space the two lines occupied disappears with
      // them (the gallery moves up into it). Rendering behaviour is untouched: the 3-second
      // committed window still governs where body effects render, and the problem-driven
      // no-person / person-mask messages still float over the grid via CategoryStatusOverlay.
    }
  }
}

/**
 * The VOLATILE status content, pinned over the gallery's top edge as a floating chip. Its
 * appearance/disappearance never relayouts the panel or the grid — this is the structural fix
 * for the "selecting an effect shakes the panel" bug (the messages used to sit between the
 * header and the grid, so every toggle resized the grid and shifted every card).
 *
 * BODY: the honest no-person message (async probe result) and the person-mask model state.
 * AI: the cutout progress / failure rows.
 */
@Composable
private fun CategoryStatusOverlay(
  viewModel: StudioViewModel,
  category: MasterEffectCategory,
  drafted: MasterEffectDefinition?,
  modifier: Modifier = Modifier
) {
  when (category) {
    MasterEffectCategory.BODY -> {
      // Honest no-person message FIRST (applies to every body effect — mask and pose alike): a
      // body effect draws on a detectable person, so a decisive "no person on this frame" probe
      // result is said out loud instead of leaving a silently unchanged preview.
      val personMissing by viewModel.bodyPersonMissing.collectAsState()
      // Only when the SELECTED effect consumes the person mask (glowing double / hand drawn /
      // electric border / electric burn / flash glassing). Nothing is shown while the gallery is
      // merely being browsed or a pose effect is selected.
      val maskStatus = if (drafted?.maskMode != null && viewModel.panelBodyRequiresPersonMask()) {
        bodyMaskStatusLine(viewModel.panelBodyClipId())
      } else null
      val personLine = if (drafted != null && personMissing) {
        "No person detected on this frame — ${drafted.displayName} draws on a visible person. " +
          "Scrub to a frame with a person or pick another clip."
      } else null
      if (personLine != null || maskStatus != null) {
        StatusChip(modifier) {
          personLine?.let {
            Text(it, fontSize = 10.sp, color = Color(0xFFFBBF24))
          }
          maskStatus?.let { line ->
            Row(verticalAlignment = Alignment.CenterVertically) {
              Text(
                line.text,
                fontSize = 10.sp,
                color = line.color,
                modifier = if (line.retryDescription != null) Modifier.weight(1f) else Modifier
              )
              line.retryDescription?.let { desc ->
                Icon(
                  Icons.Default.Refresh,
                  contentDescription = desc,
                  tint = EffectsBlue,
                  modifier = Modifier
                    .size(18.dp)
                    .clickable { viewModel.retryBackgroundRemoval() }
                )
              }
            }
          }
        }
      }
    }
    MasterEffectCategory.AI -> {
      val status by SubjectCutoutRegistry.status.collectAsState()
      val detail by SubjectCutoutRegistry.statusDetail.collectAsState()
      when (status) {
        CutoutStatus.WORKING -> {
          StatusChip(modifier) {
            LinearProgressIndicator(
              color = EffectsBlue,
              trackColor = EffectsBorder,
              modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
            )
            Text("Detecting the subject on-device…", fontSize = 10.sp, color = TextSecondary)
          }
        }
        CutoutStatus.UNAVAILABLE -> {
          StatusChip(modifier) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              Text(
                "Background removal unavailable${detail?.let { ": $it" } ?: ""}",
                fontSize = 10.sp,
                color = Color(0xFFF87171),
                modifier = Modifier.weight(1f)
              )
              Icon(
                Icons.Default.Refresh,
                contentDescription = "Retry background removal",
                tint = EffectsBlue,
                modifier = Modifier
                  .size(18.dp)
                  .clickable { viewModel.retryBackgroundRemoval() }
              )
            }
          }
        }
        else -> {}
      }
    }
    else -> Unit
  }
}

/** One resolved status message: what to say, in which colour, and whether a Retry is offered. */
private data class StatusLine(val text: String, val color: Color, val retryDescription: String? = null)

/**
 * The person-mask model status for a selected mask preset, resolved to plain data (or null when
 * everything is healthy — nothing is said, per the panel's honest-minimal contract):
 * Checking is covered by the WORKING branch; Available says nothing; Unavailable says WHY (the
 * real exception text, not a generic guess) and offers Retry.
 */
@Composable
private fun bodyMaskStatusLine(draftedClipId: String?): StatusLine? {
  val status by SubjectCutoutRegistry.status.collectAsState()
  val detail by SubjectCutoutRegistry.statusDetail.collectAsState()
  val modelState by com.example.engine.ai.cutout.SubjectMaskWorker.availability.collectAsState()
  // The WORKING status is PROCESS-GLOBAL (any clip's segmentation — background removal, another
  // clip's body effect — sets it). Binding the chip to the DRAFTED clip stops it from claiming
  // "Preparing the person mask…" for an effect whose target is not the clip being segmented
  // (the screenshot combination: mask chip + "Applies to: no video clip on the timeline" +
  // black preview). A foreign clip's progress ⇒ say nothing about this effect's mask.
  val foreignSegmentation = draftedClipId != null &&
    SubjectCutoutRegistry.progress.value?.clipId?.takeIf { it != draftedClipId } != null
  return when {
    status == CutoutStatus.UNAVAILABLE -> StatusLine(
      "Person segmentation unavailable${detail?.let { ": $it" } ?: ""} — this effect needs the person mask.",
      Color(0xFFF87171),
      "Retry person segmentation",
    )
    status == CutoutStatus.WORKING && !foreignSegmentation -> StatusLine(
      "Preparing the person mask…",
      TextSecondary,
    )
    modelState is SegmentationAvailability.Unavailable -> StatusLine(
      "Person segmentation failed to initialize: ${(modelState as SegmentationAvailability.Unavailable).reason}",
      Color(0xFFF87171),
      "Retry person segmentation model initialization",
    )
    else -> null
  }
}

/**
 * Floating status chip: translucent panel background for readability over the cards, and
 * animateContentSize so a message swapping inside the chip never jumps the grid beneath it
 * (the chip's own height change is animated in place; the gallery geometry is untouched).
 */
@Composable
private fun StatusChip(
  modifier: Modifier = Modifier,
  content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
  Column(
    modifier = modifier
      .animateContentSize()
      .background(statusChipBackground, RoundedCornerShape(10.dp))
      .border(1.dp, EffectsBorder, RoundedCornerShape(10.dp))
      .padding(horizontal = 10.dp, vertical = 5.dp),
    content = content
  )
}

@Composable
private fun EmptyTargetMessage(
  category: MasterEffectCategory,
  timelineHasImage: Boolean,
  modifier: Modifier = Modifier,
  bodyTargetUnsupported: Boolean = false,
  photoTargetIsVideo: Boolean = false,
) {
  val message = if (photoTargetIsVideo) {
    "A video clip is selected. Photo Effects apply to photo clips — tap a photo on the timeline first."
  } else if (bodyTargetUnsupported) {
    "Body Effects require a video, sticker, or shape layer. The selected photo is not a supported target."
  } else when (category) {
    MasterEffectCategory.VIDEO -> "Add a video or photo clip to the timeline first, then open Effects."
    MasterEffectCategory.PHOTO ->
      // timelineHasImage counts photo overlays too: when a photo exists but is not the resolved
      // target, "No photo clip found" would be a LIE — tell the user to tap the photo instead.
      if (timelineHasImage) {
        "Tap a photo on the timeline to apply photo effects."
      } else {
        "No photo clip found. Import a photo, then tap it on the timeline to apply photo effects."
      }
    MasterEffectCategory.BODY -> "Select a video, sticker, or shape layer — Body Effects need a real detection source or layer alpha."
    MasterEffectCategory.AI -> "Select a video or photo clip on the timeline to use AI effects."
  }
  Box(modifier = modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
    Text(message, fontSize = 12.sp, color = TextSecondary, textAlign = TextAlign.Center)
  }
}

/**
 * Grid card. CapCut-style live-rendered preview: the card's media tile shows the preset's REAL
 * rendered appearance on a representative video frame (animated presets loop their ~3s preview,
 * static presets show their accurate rendered frame) produced by the same engine the main preview
 * runs. While the preview renders (or when nothing rendered), the card falls back to the supplied
 * reference image / themed icon — never a fake placeholder pretending to be the effect.
 */
@Composable
private fun EffectCard(
  icon: ImageVector,
  label: String,
  description: String,
  selected: Boolean,
  onClick: () -> Unit,
  thumbnailRes: Int? = null,
  thumb: EffectThumbnailController.EffectThumbUi? = null,
) {
  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = Modifier
      .clip(RoundedCornerShape(12.dp))
      .background(if (selected) EffectsCardSelectedBg else EffectsCardBg)
      .then(
        if (selected) Modifier.border(2.dp, selectionGradient, RoundedCornerShape(12.dp))
        else Modifier.border(1.dp, EffectsBorder, RoundedCornerShape(12.dp))
      )
      .clickable(onClick = onClick)
      .semantics { contentDescription = description }
      .padding(vertical = 8.dp, horizontal = 2.dp)
  ) {
    Box(contentAlignment = Alignment.Center) {
      EffectThumbMedia(icon = icon, thumbnailRes = thumbnailRes, thumb = thumb, selected = selected)
      if (selected) {
        Box(
          modifier = Modifier
            .align(Alignment.TopEnd)
            .size(16.dp)
            .clip(CircleShape)
            .background(EffectsGreen),
          contentAlignment = Alignment.Center
        ) {
          Icon(Icons.Default.Check, contentDescription = null, tint = Color.Black, modifier = Modifier.size(11.dp))
        }
      }
    }
    Spacer(Modifier.height(5.dp))
    Text(
      label,
      fontSize = 9.5.sp,
      color = TextPrimary,
      textAlign = TextAlign.Center,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
      lineHeight = 11.sp
    )
  }
}

/** The card's media tile: the live-rendered preview, falling back to the reference image / icon. */
@Composable
private fun EffectThumbMedia(
  icon: ImageVector,
  thumbnailRes: Int?,
  thumb: EffectThumbnailController.EffectThumbUi?,
  selected: Boolean,
) {
  val ready = thumb as? EffectThumbnailController.EffectThumbUi.Ready
  val pending = thumb as? EffectThumbnailController.EffectThumbUi.Pending
  if (ready != null && ready.frames.isNotEmpty()) {
    // Rendered preview (static: one accurate frame; animated: the ~3s loop stepped at the
    // preset's fps). Frames decode off the UI thread; only ONE bitmap lives per card.
    var frameIndex by remember(ready.sourceKey) { mutableStateOf(0) }
    if (ready.animated && ready.frames.size > 1) {
      LaunchedEffect(ready.sourceKey, ready.frames.size, ready.fps) {
        val stepMs = if (ready.fps > 0) 1000L / ready.fps else 125L
        while (true) {
          delay(stepMs)
          frameIndex = (frameIndex + 1) % ready.frames.size
        }
      }
    }
    val bitmap by produceState<Bitmap?>(
      initialValue = null,
      key1 = ready.sourceKey,
      key2 = frameIndex,
    ) {
      value = withContext(Dispatchers.IO) {
        runCatching {
          BitmapFactory.decodeFile(ready.frames[frameIndex % ready.frames.size].absolutePath)
        }.getOrNull()
      }
    }
    Box(
      modifier = Modifier
        .size(width = 64.dp, height = 78.dp)
        .clip(RoundedCornerShape(10.dp))
        .background(Color.Black.copy(alpha = 0.35f))
    ) {
      val bmp = bitmap
      if (bmp != null && !bmp.isRecycled) {
        Image(
          bitmap = bmp.asImageBitmap(),
          contentDescription = null,
          contentScale = ContentScale.Crop,
          modifier = Modifier.fillMaxSize()
        )
      } else {
        // Frame still decoding: hold the loading fallback underneath instead of flashing.
        EffectThumbFallback(icon, thumbnailRes, selected)
      }
    }
  } else {
    Box {
      EffectThumbFallback(icon, thumbnailRes, selected)
      // Lightweight indicator while the REAL preview renders in the background (spec: loading
      // ke dauran lightweight indicator, phir actual result replace kare) — the fallback stays
      // visible underneath so the card never flashes empty.
      if (pending != null) ThumbPendingBadge()
    }
  }
}

/** Small unobtrusive spinner shown on a card whose real rendered preview is still rendering. */
@Composable
private fun BoxScope.ThumbPendingBadge() {
  CircularProgressIndicator(
    strokeWidth = 1.5.dp,
    color = EffectsBlue,
    trackColor = EffectsBorder,
    modifier = Modifier
      .align(Alignment.BottomEnd)
      .padding(4.dp)
      .size(12.dp)
  )
}

/** Loading / failed fallback: the supplied reference image when one exists, else the themed icon. */
@Composable
private fun EffectThumbFallback(icon: ImageVector, thumbnailRes: Int?, selected: Boolean) {
  Box(
    modifier = Modifier
      .size(width = 64.dp, height = 78.dp)
      .clip(RoundedCornerShape(10.dp))
      .background(EffectsBorder.copy(alpha = 0.6f)),
    contentAlignment = Alignment.Center
  ) {
    if (thumbnailRes != null) {
      // EXPORT CRASH FIX (2026-11-14 device report: tapping Export killed the app with
      // "IllegalArgumentException: Only VectorDrawables and rasterized asset types are
      // supported"). Compose's painterResource takes an XML branch for any resource whose
      // resolved path ends in ".xml" and throws when the root tag is not <vector>. After a
      // silent app update OEMs keep the old process alive, and the stale R.drawable id can
      // then resolve to ANY entry in the new resources.arsc — including a layer-list XML —
      // so the preset thumbnails crashed the first time the effects page composed (which
      // happened during the export-triggered measure pass). BitmapFactory.decodeResource
      // never takes that branch: it decodes real rasters (identical rendering on the normal
      // path) and returns null for undecodable/mismatched entries, so the card falls back to
      // the themed glyph instead of killing the whole export flow.
      val context = LocalContext.current
      val bmp = remember(thumbnailRes) {
        runCatching { BitmapFactory.decodeResource(context.resources, thumbnailRes) }.getOrNull()
      }
      if (bmp != null) {
        Image(
          bitmap = bmp.asImageBitmap(),
          contentDescription = null,
          contentScale = ContentScale.Crop,
          modifier = Modifier.fillMaxSize()
        )
      } else {
        Icon(icon, contentDescription = null, tint = if (selected) EffectsGreen else EffectsBlue, modifier = Modifier.size(22.dp))
      }
    } else {
      Icon(icon, contentDescription = null, tint = if (selected) EffectsGreen else EffectsBlue, modifier = Modifier.size(22.dp))
    }
  }
}

/** A clearly-labelled routing card for effects that live in the Motion Tracking pipeline. */
@Composable
private fun RouteCard(definition: MasterEffectDefinition, onClick: () -> Unit) {
  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = Modifier
      .clip(RoundedCornerShape(12.dp))
      .background(EffectsCardBg)
      .border(1.dp, EffectsBlue.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
      .clickable(onClick = onClick)
      .semantics {
        contentDescription = "${definition.displayName}. ${definition.description}"
      }
      .padding(vertical = 8.dp, horizontal = 2.dp)
  ) {
    Box(
      modifier = Modifier
        .size(34.dp)
        .clip(CircleShape)
        .background(EffectsBlue.copy(alpha = 0.18f)),
      contentAlignment = Alignment.Center
    ) {
      Icon(Icons.Default.TrackChanges, contentDescription = null, tint = EffectsBlue, modifier = Modifier.size(18.dp))
    }
    Spacer(Modifier.height(5.dp))
    Text(
      definition.displayName,
      fontSize = 9.5.sp,
      color = TextPrimary,
      textAlign = TextAlign.Center,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
      lineHeight = 11.sp
    )
    Text(
      definition.routeLabel ?: "Open",
      fontSize = 8.sp,
      color = EffectsBlue,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis
    )
  }
}

/**
 * The supplied reference thumbnails for the ACTIVE Body Effects set — real frames extracted
 * from the user's uploaded portrait reference, one per preset, mapped in the preset order the
 * catalogue lists them. Everything else (Video / Photo / AI / legacy ids) renders its themed
 * glyph exactly as before.
 */
private fun thumbnailFor(definition: MasterEffectDefinition): Int? = when (definition.id) {
  "body_glowing_double" -> com.example.R.drawable.preset_thumb_01
  "body_flame_eyes" -> com.example.R.drawable.preset_thumb_02
  "body_butterfly_dreams" -> com.example.R.drawable.preset_thumb_03
  "body_streamer_stroke" -> com.example.R.drawable.preset_thumb_04
  "body_struck" -> com.example.R.drawable.preset_thumb_05
  "body_lightning_eyes" -> com.example.R.drawable.preset_thumb_06
  "body_hand_drawn" -> com.example.R.drawable.preset_thumb_07
  "body_electric_border" -> com.example.R.drawable.preset_thumb_08
  "body_electric_burn" -> com.example.R.drawable.preset_thumb_09
  "body_flash_glassing" -> com.example.R.drawable.preset_thumb_10
  else -> null
}

private fun iconFor(definition: MasterEffectDefinition): ImageVector = when (definition.id) {
  "video_glitch" -> Icons.Default.Bolt
  "video_rgb_split" -> Icons.Default.Palette
  "video_vhs" -> Icons.Default.Videocam
  "video_crt" -> Icons.Default.Tv
  "video_glow" -> Icons.Default.Flare
  "video_halo_glow" -> Icons.Default.WbTwilight
  "video_blur" -> Icons.Default.BlurOn
  "video_soft_focus" -> Icons.Default.BlurLinear
  "video_motion_blur" -> Icons.Default.BlurLinear
  "video_sharpen" -> Icons.Default.Tune
  "video_mosaic" -> Icons.Default.GridOn
  "video_vignette" -> Icons.Default.AllInclusive
  "video_noise" -> Icons.Default.Grain
  "video_distortion" -> Icons.Default.Transform
  "video_wave" -> Icons.Default.Waves
  "video_shockwave" -> Icons.Default.Waves
  "video_fisheye" -> Icons.Default.VideoSettings
  "video_mirror" -> Icons.Default.Flip
  "video_lens_flare" -> Icons.Default.WbSunny
  "video_solar_flare" -> Icons.Default.WbSunny
  "video_light_leak" -> Icons.Default.WbTwilight
  "video_golden_hour" -> Icons.Default.WbTwilight
  "video_bokeh" -> Icons.Default.Flare
  "video_prism" -> Icons.Default.AllInclusive
  "video_flash" -> Icons.Default.FlashOn
  "video_strobe" -> Icons.Default.Highlight
  "video_shake" -> Icons.Default.Vibration
  "video_zoom_pulse" -> Icons.Default.ZoomIn
  "video_spin" -> Icons.Default.RotateRight
  "video_acid" -> Icons.Default.AutoFixHigh
  "photo_polaroid" -> Icons.Default.Photo
  "photo_sepia" -> Icons.Default.FilterVintage
  "photo_oil_paint" -> Icons.Default.Brush
  "photo_halftone" -> Icons.Default.GridOn
  "photo_comic" -> Icons.Default.Gesture
  "photo_thermal" -> Icons.Default.Thermostat
  "photo_blueprint" -> Icons.Default.Architecture
  "photo_pop_art" -> Icons.Default.Palette
  "photo_watercolor" -> Icons.Default.Brush
  "photo_charcoal" -> Icons.Default.Draw
  "photo_pastel" -> Icons.Default.Colorize
  "photo_color_pop" -> Icons.Default.Colorize
  "photo_y2k" -> Icons.Default.Star
  "photo_digicam" -> Icons.Default.PhotoCamera
  "photo_old_paper" -> Icons.Default.Layers
  "photo_stamp" -> Icons.Default.Approval
  "photo_manga" -> Icons.Default.MenuBook
  "photo_double_exposure" -> Icons.Default.Layers
  // The ACTIVE Body Effects set (thumbnails render instead of these glyphs — icons stay as
  // the honest fallback if a drawable is ever missing). The removed legacy body preset ids
  // (body_slim / body_silhouette / body_neon_outline / ...) have no icon branches: they are
  // gone from MasterEffectRegistry, so their ids can never reach this function again.
  "body_glowing_double" -> Icons.Default.AutoAwesome
  "body_flame_eyes" -> Icons.Default.Whatshot
  "body_butterfly_dreams" -> Icons.Default.FilterVintage
  "body_streamer_stroke" -> Icons.Default.Gesture
  "body_struck" -> Icons.Default.FlashOn
  "body_lightning_eyes" -> Icons.Default.Bolt
  "body_hand_drawn" -> Icons.Default.Draw
  "body_electric_border" -> Icons.Default.Timeline
  "body_electric_burn" -> Icons.Default.Whatshot
  "body_flash_glassing" -> Icons.Default.Grain
  "ai_bg_remove" -> Icons.Default.PersonRemove
  else -> Icons.Default.MovieFilter
}
