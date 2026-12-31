package com.example.ui.screens

import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.exoplayer.ExoPlayer
import com.example.engine.media.VideoThumbnailManager
import com.example.ui.components.text.*
import com.example.ui.components.captions.AutoCaptionsFloatingProgress
import com.example.engine.effects.media3.LivePreviewLook
import com.example.engine.effects.media3.PreviewDisplayFilter
import com.example.engine.effects.media3.PreviewLookPolicy
import com.example.ui.components.navigation.*
import coil.compose.AsyncImage
import android.view.ViewGroup
import android.widget.FrameLayout
import android.view.LayoutInflater
import com.example.R
import com.example.engine.composition.VideoEffectRenderer
import com.example.data.presets.StockMediaCatalog
import com.example.domain.model.*
import com.example.engine.SelectedTrackElement
import com.example.engine.export.ExportState
import com.example.ui.components.InteractiveTransformOverlay
import com.example.ui.components.player.PreviewVideoSurfaceRegistry
import com.example.ui.AppScreen
import com.example.ui.EditorToolbarTab
import android.content.res.Configuration
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.zIndex
import com.example.ui.StudioViewModel
import com.example.ui.components.animation.AnimationsToolPanel
import com.example.ui.components.animation.AdvancedAnimationPanel
import com.example.ui.components.TransitionsPanel
import com.example.ui.components.trim.VideoTrimmingToolPanel
import com.example.ui.components.formatDuration
import com.example.ui.components.formatDurationShort
import com.example.ui.components.timeline.*
import com.example.ui.theme.*
import kotlin.math.sin

/** CP-06: name-based saver for the nullable text-tool modal state (enum is not Parcelable). */
private val textToolCategorySaver = Saver<TextToolCategory?, String>(
  save = { it?.name ?: "" },
  restore = { name ->
    if (name.isEmpty()) null else TextToolCategory.values().firstOrNull { it.name == name }
  }
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier
) {
  val context = LocalContext.current
  val projectName by viewModel.activeProjectName.collectAsState()
  val aspectRatio by viewModel.activeAspectRatio.collectAsState()
  val timeline by viewModel.timelineEngine.timeline.collectAsState()
  val livePreviewLook by viewModel.livePreviewLook.collectAsState()
  // XC-02/TL-10: the playhead State is collected here but NOT read at this scope. A delegated
  // read at root scope used to re-run this whole ~4000-line screen on every playback tick
  // (MasterPlaybackClock emits per vsync). The State object is passed down and read inside the
  // leaf composables that render it (preview surface, timecodes, timeline CTI, overlays).
  val playheadState = viewModel.timelineEngine.currentPositionMs.collectAsState()
  val isPlaying by viewModel.timelineEngine.isPlaying.collectAsState()
  // Overlay clips whose video player exists, so PIP layers switch from placeholder to video
  // as soon as the player is created.
  val overlayPlayerIds by viewModel.playbackEngine.overlayPlayerIds.collectAsState()
  val playerGeneration by viewModel.playbackEngine.playerGeneration.collectAsState()
  val previewPlayer = remember(playerGeneration) { viewModel.playbackEngine.player }
  val canUndo by viewModel.timelineEngine.canUndo.collectAsState()
  val canRedo by viewModel.timelineEngine.canRedo.collectAsState()
  val selectedElement by viewModel.timelineEngine.selectedElement.collectAsState()
  val activeTab by viewModel.activeToolbarTab.collectAsState()
  val trackingUiState by viewModel.motionTrackingState.collectAsState()
  val trackingProgressState by viewModel.trackingProgressState.collectAsState()
  val isSnapping by viewModel.timelineEngine.isSnappingEnabled.collectAsState()
  val timelineZoom by viewModel.timelineEngine.timelineZoom.collectAsState()
  val selectedClipIds by viewModel.timelineEngine.selectedClipIds.collectAsState()
  val isMultiSelectMode by viewModel.timelineEngine.isMultiSelectMode.collectAsState()
  val snapIndicatorMs by viewModel.timelineEngine.snapIndicatorMs.collectAsState()
  val isMagnetic by viewModel.timelineEngine.isMagneticEnabled.collectAsState()
  val clipboardClips by viewModel.timelineEngine.clipboardClips.collectAsState()
  val selectedKeyframeIds by viewModel.timelineEngine.selectedKeyframeIds.collectAsState()
  val saveState by viewModel.saveState.collectAsState()
  val missingMediaList by viewModel.missingMediaList.collectAsState()
  val activeResolution by viewModel.activeResolution.collectAsState()
  val activeFps by viewModel.activeFps.collectAsState()
  val activeSampleRate by viewModel.activeSampleRate.collectAsState()
  val activeCanvasColor by viewModel.activeCanvasColor.collectAsState()
  val exportState by viewModel.videoExporter.exportState.collectAsState()
  // Export redesign: the editor's Export button opens the 50%-height Export Settings bottom
  // sheet (no navigation); the floating progress overlay renders from exportState while the
  // export runs, so the user never leaves the editor.
  var showExportSheet by remember { mutableStateOf(false) }
  val waveformStyle by viewModel.waveformStyle.collectAsState()
  val selectedTransitionCutIndex by viewModel.timelineEngine.selectedTransitionCutIndex.collectAsState()
  val timelineFps by viewModel.timelineEngine.timelineFps.collectAsState()
  val isFrameSnapping by viewModel.timelineEngine.isFrameSnapping.collectAsState()
  val isTracksSyncEnabled by viewModel.timelineEngine.isTracksSyncEnabled.collectAsState()
  val editorTools by viewModel.editorTools.collectAsState()

  LaunchedEffect(Unit) {
    com.example.diagnostics.CrashReport.breadcrumb("editor: composed, before engine updateTimeline")
    viewModel.playbackEngine.updateTimeline(viewModel.timelineEngine.timeline.value)
    com.example.diagnostics.CrashReport.breadcrumb("editor: updateTimeline ok")
    viewModel.seekTo(viewModel.timelineEngine.currentPositionMs.value)
    com.example.diagnostics.CrashReport.breadcrumb("editor: seekTo ok")
  }

  val configuration = LocalConfiguration.current
  val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
  val coroutineScope = rememberCoroutineScope()
  // Layers panel visibility. Opened by the header's Layers button; the panel itself is the
  // floating LayersPanel (components/layers) anchored under the header. The old side-drawer
  // (components/timeline/LayersDrawer) is intentionally not mounted: it could only swap list
  // positions, which the renderer ignores because it sorts by trackIndex.
  var isLayersOpen by remember { mutableStateOf(false) }

  var showRenameDialog by remember { mutableStateOf(false) }
  var showSpeedDialog by remember { mutableStateOf(false) }
  var showProjectSettingsDialog by remember { mutableStateOf(false) }
  var showRelinkMediaDialog by remember { mutableStateOf(false) }
  var isFullscreenPreview by remember { mutableStateOf(false) }
  var showMoreToolsDialog by remember { mutableStateOf(false) }
  var isEditToolsOpen by remember { mutableStateOf(false) }
  var isTextToolsOpen by rememberSaveable { mutableStateOf(false) }
  // CP-06: text-tools panel state survives process death / config change. TextToolCategory is a
  // plain enum (not Parcelable), so it saves through an explicit name-based Saver; an unknown
  // restored name (enum constant removed between releases) restores to the closed/default state.
  var activeTextToolModal by rememberSaveable(stateSaver = textToolCategorySaver) { mutableStateOf<TextToolCategory?>(null) }
  var showDrawingDialog by remember { mutableStateOf(false) }
  var showOpacityDialog by remember { mutableStateOf(false) }
  var pendingReplaceClipId by remember { mutableStateOf<String?>(null) }
  var draggedTransitionType by remember { mutableStateOf<TransitionType?>(null) }

  androidx.activity.compose.BackHandler(enabled = activeTextToolModal != null || isTextToolsOpen || activeTab != null || isEditToolsOpen) {
    if (activeTextToolModal != null) {
      activeTextToolModal = null
    } else if (isTextToolsOpen) {
      isTextToolsOpen = false
    } else if (activeTab != null) {
      viewModel.setActiveToolbarTab(null)
    } else if (isEditToolsOpen) {
      isEditToolsOpen = false
    }
  }

  val replaceMediaPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.PickVisualMedia()
  ) { uri ->
    val clipId = pendingReplaceClipId
    if (uri != null && clipId != null) {
      // Dispatchers.Default: extractMetadata (MediaMetadataRetriever) blocks for hundreds of ms
      // per file - running it on the main dispatcher froze the UI / risked ANRs during import.
      coroutineScope.launch(Dispatchers.Default) {
        val persistentPath = com.example.engine.media.MediaPersistenceManager.persistMedia(
          context = context,
          sourceUriString = uri.toString(),
          suggestedName = "Replaced Media"
        )
        // Extract the REAL kind of the new media (the Replace Media tool allows swapping a photo
        // for a video or vice versa); replaceMedia keeps the old isVideo when none is passed,
        // which used to leave a video typed as a photo (or the reverse) after a swap.
        val meta = com.example.engine.media.MediaMetadataHelper.extractMetadata(context, persistentPath)
        viewModel.timelineEngine.replaceMedia(
          clipId = clipId,
          newUri = persistentPath,
          newName = "Replaced Media",
          newDurationMs = meta.durationMs,
          isVideo = meta.isVideo
        )
        pendingReplaceClipId = null
      }
    }
  }

  // Fallback Media Picker Launcher using GET_CONTENT
  val genericMediaPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.GetMultipleContents()
  ) { uris: List<Uri> ->
    if (uris.isNotEmpty()) {
      // Dispatchers.Default: extractMetadata (MediaMetadataRetriever) blocks for hundreds of ms
      // per file - running it on the main dispatcher froze the UI / risked ANRs during import.
      coroutineScope.launch(Dispatchers.Default) {
        uris.forEach { uri ->
          try {
            val fileName = getFileNameFromUri(context, uri) ?: uri.lastPathSegment ?: "Imported Media"

            val persistentPath = com.example.engine.media.MediaPersistenceManager.persistMedia(
              context = context,
              sourceUriString = uri.toString(),
              suggestedName = fileName
            )

            val metadata = com.example.engine.media.MediaMetadataHelper.extractMetadata(
              context,
              persistentPath,
              defaultImageDurationMs = 3000L
            )

            viewModel.checkAndAutoConfigureCanvasFromMedia(
              width = metadata.width,
              height = metadata.height,
              rotationDegrees = metadata.rotationDegrees,
              frameRate = metadata.frameRate
            )

            viewModel.timelineEngine.addVideoClip(
              uri = persistentPath,
              name = fileName,
              isVideo = metadata.isVideo,
              durationMs = metadata.durationMs,
              atPlayhead = true,
              width = metadata.width,
              height = metadata.height,
              rotationDegrees = metadata.rotationDegrees,
              frameRate = metadata.frameRate,
              mimeType = metadata.mimeType,
              hasAudio = metadata.hasAudio
            )
          } catch (e: Throwable) {
            android.util.Log.e("EditorScreen", "Error importing fallback media", e)
          }
        }
      }
    }
  }

  // Gallery / Media Picker Launcher for Timeline '+' Button (Videos & Images)
  val timelineMediaPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.PickMultipleVisualMedia()
  ) { uris: List<Uri> ->
    if (uris.isNotEmpty()) {
      // Dispatchers.Default: extractMetadata (MediaMetadataRetriever) blocks for hundreds of ms
      // per file - running it on the main dispatcher froze the UI / risked ANRs during import.
      coroutineScope.launch(Dispatchers.Default) {
        uris.forEach { uri ->
          try {
            val fileName = getFileNameFromUri(context, uri) ?: uri.lastPathSegment ?: "Imported Media"

            val persistentPath = com.example.engine.media.MediaPersistenceManager.persistMedia(
              context = context,
              sourceUriString = uri.toString(),
              suggestedName = fileName
            )

            val metadata = com.example.engine.media.MediaMetadataHelper.extractMetadata(
              context,
              persistentPath,
              defaultImageDurationMs = 3000L
            )

            // Authoritatively configure project canvas from first imported video
            viewModel.checkAndAutoConfigureCanvasFromMedia(
              width = metadata.width,
              height = metadata.height,
              rotationDegrees = metadata.rotationDegrees,
              frameRate = metadata.frameRate
            )

            viewModel.timelineEngine.addVideoClip(
              uri = persistentPath,
              name = fileName,
              isVideo = metadata.isVideo,
              durationMs = metadata.durationMs,
              atPlayhead = true,
              width = metadata.width,
              height = metadata.height,
              rotationDegrees = metadata.rotationDegrees,
              frameRate = metadata.frameRate,
              mimeType = metadata.mimeType,
              hasAudio = metadata.hasAudio
            )
          } catch (e: Throwable) {
            android.util.Log.e("EditorScreen", "Error importing media", e)
          }
        }
      }
    }
  }

  val safeLaunchMediaPicker: () -> Unit = {
    try {
      timelineMediaPickerLauncher.launch(
        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
      )
    } catch (e: Throwable) {
      try {
        genericMediaPickerLauncher.launch("video/*,image/*")
      } catch (e2: Throwable) {
        viewModel.setActiveToolbarTab(EditorToolbarTab.MEDIA)
      }
    }
  }

  // Gallery / Media Picker Launcher directly for Overlay / PIP (Videos & Images)
  val overlayMediaPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.PickMultipleVisualMedia()
  ) { uris: List<Uri> ->
    if (uris.isNotEmpty()) {
      // Dispatchers.Default: extractMetadata (MediaMetadataRetriever) blocks for hundreds of ms
      // per file - running it on the main dispatcher froze the UI / risked ANRs during import.
      coroutineScope.launch(Dispatchers.Default) {
        uris.forEach { uri ->
          try {
            val fileName = getFileNameFromUri(context, uri) ?: uri.lastPathSegment ?: "Overlay Media"

            val persistentPath = com.example.engine.media.MediaPersistenceManager.persistMedia(
              context = context,
              sourceUriString = uri.toString(),
              suggestedName = fileName
            )

            val metadata = com.example.engine.media.MediaMetadataHelper.extractMetadata(
              context,
              persistentPath,
              defaultImageDurationMs = 3000L
            )

            viewModel.timelineEngine.addOverlayClip(
              uri = persistentPath,
              name = fileName,
              isVideo = metadata.isVideo,
              durationMs = metadata.durationMs,
              width = metadata.width,
              height = metadata.height,
              rotationDegrees = metadata.rotationDegrees,
              frameRate = metadata.frameRate,
              mimeType = metadata.mimeType,
              hasAudio = metadata.hasAudio
            )
          } catch (e: Throwable) {
            android.util.Log.e("EditorScreen", "Error importing overlay media", e)
          }
        }
      }
    }
  }

  // Fallback Generic Media Picker Launcher for Overlay
  val genericOverlayPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.GetMultipleContents()
  ) { uris: List<Uri> ->
    if (uris.isNotEmpty()) {
      // Dispatchers.Default: extractMetadata (MediaMetadataRetriever) blocks for hundreds of ms
      // per file - running it on the main dispatcher froze the UI / risked ANRs during import.
      coroutineScope.launch(Dispatchers.Default) {
        uris.forEach { uri ->
          try {
            val fileName = getFileNameFromUri(context, uri) ?: uri.lastPathSegment ?: "Overlay Media"

            val persistentPath = com.example.engine.media.MediaPersistenceManager.persistMedia(
              context = context,
              sourceUriString = uri.toString(),
              suggestedName = fileName
            )

            val metadata = com.example.engine.media.MediaMetadataHelper.extractMetadata(
              context,
              persistentPath,
              defaultImageDurationMs = 3000L
            )

            viewModel.timelineEngine.addOverlayClip(
              uri = persistentPath,
              name = fileName,
              isVideo = metadata.isVideo,
              durationMs = metadata.durationMs,
              width = metadata.width,
              height = metadata.height,
              rotationDegrees = metadata.rotationDegrees,
              frameRate = metadata.frameRate,
              mimeType = metadata.mimeType,
              hasAudio = metadata.hasAudio
            )
          } catch (e: Throwable) {
            android.util.Log.e("EditorScreen", "Error importing overlay fallback media", e)
          }
        }
      }
    }
  }

  val safeLaunchOverlayPicker: () -> Unit = {
    try {
      overlayMediaPickerLauncher.launch(
        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
      )
    } catch (e: Throwable) {
      try {
        genericOverlayPickerLauncher.launch("video/*,image/*")
      } catch (e2: Throwable) {
        android.util.Log.e("EditorScreen", "Failed to launch overlay gallery picker", e2)
      }
    }
  }

  val trackedOverlayPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.PickVisualMedia()
  ) { uri: Uri? ->
    if (uri == null) {
      viewModel.cancelPendingTrackedAttachment()
      return@rememberLauncherForActivityResult
    }
    // Dispatchers.Default: blocking media work must not run on the main dispatcher.
    coroutineScope.launch(Dispatchers.Default) {
      try {
        val fileName = getFileNameFromUri(context, uri) ?: uri.lastPathSegment ?: "Overlay Image"
        val persistentPath = com.example.engine.media.MediaPersistenceManager.persistMedia(
          context = context,
          sourceUriString = uri.toString(),
          suggestedName = fileName
        )
        val metadata = com.example.engine.media.MediaMetadataHelper.extractMetadata(
          context,
          persistentPath,
          defaultImageDurationMs = 3000L
        )
        val added = viewModel.addTrackedOverlayFromPersistedMedia(
          uri = persistentPath,
          name = fileName,
          isVideo = metadata.isVideo,
          durationMs = metadata.durationMs,
          width = metadata.width,
          height = metadata.height,
          rotationDegrees = metadata.rotationDegrees,
          frameRate = metadata.frameRate,
          mimeType = metadata.mimeType,
          hasAudio = metadata.hasAudio
        )
        if (!added) {
          android.util.Log.w("EditorScreen", "Tracked overlay import skipped for $fileName")
        }
      } catch (e: Throwable) {
        android.util.Log.e("EditorScreen", "Error importing tracked overlay image", e)
        viewModel.cancelPendingTrackedAttachment()
      }
    }
  }

  val genericTrackedOverlayPickerLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.GetContent()
  ) { uri: Uri? ->
    if (uri == null) {
      viewModel.cancelPendingTrackedAttachment()
      return@rememberLauncherForActivityResult
    }
    // Dispatchers.Default: blocking media work must not run on the main dispatcher.
    coroutineScope.launch(Dispatchers.Default) {
      try {
        val fileName = uri.lastPathSegment ?: "Overlay Image"
        val persistentPath = com.example.engine.media.MediaPersistenceManager.persistMedia(
          context = context,
          sourceUriString = uri.toString(),
          suggestedName = fileName
        )
        val metadata = com.example.engine.media.MediaMetadataHelper.extractMetadata(
          context,
          persistentPath,
          defaultImageDurationMs = 3000L
        )
        viewModel.addTrackedOverlayFromPersistedMedia(
          uri = persistentPath,
          name = fileName,
          isVideo = metadata.isVideo,
          durationMs = metadata.durationMs,
          width = metadata.width,
          height = metadata.height,
          rotationDegrees = metadata.rotationDegrees,
          frameRate = metadata.frameRate,
          mimeType = metadata.mimeType,
          hasAudio = metadata.hasAudio
        )
      } catch (e: Throwable) {
        android.util.Log.e("EditorScreen", "Error importing tracked overlay fallback image", e)
        viewModel.cancelPendingTrackedAttachment()
      }
    }
  }

  val pendingTrackedOverlayPick by viewModel.pendingTrackedOverlayPick.collectAsState()
  LaunchedEffect(pendingTrackedOverlayPick) {
    if (!pendingTrackedOverlayPick) return@LaunchedEffect
    viewModel.consumeTrackedOverlayPickRequest()
    try {
      trackedOverlayPickerLauncher.launch(
        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
      )
    } catch (e: Throwable) {
      try {
        genericTrackedOverlayPickerLauncher.launch("image/*")
      } catch (e2: Throwable) {
        android.util.Log.e("EditorScreen", "Failed to launch tracked overlay picker", e2)
        viewModel.cancelPendingTrackedAttachment()
      }
    }
  }

  val handleToolClick: (EditorToolItem) -> Unit = { tool ->
    when (val route = tool.resolveRoute()) {
      EditorToolRoute.Split -> viewModel.timelineEngine.splitAtPlayhead()
      EditorToolRoute.Export -> {
        viewModel.saveCurrentProject()
        // Export redesign: the 50%-height Export Settings bottom sheet opens over the editor;
        // progress renders in the floating overlay (no standalone export screen).
        showExportSheet = true
      }
      EditorToolRoute.TextMenu -> {
        // Tapping the TEXT tool only opens the text submenu (Auto Captions / Add Text /
        // Text Templates). No panel opens by itself: a panel opens when the user PICKS an
        // item (onSelectTextTool below — it clears the selection before spawning a new clip,
        // so "Add Text" always starts a fresh text track).
        isTextToolsOpen = true
        isEditToolsOpen = false
        viewModel.setActiveToolbarTab(null)
      }
      EditorToolRoute.EditMenu -> {
        isEditToolsOpen = true
        isTextToolsOpen = false
        viewModel.setActiveToolbarTab(null)
      }
      EditorToolRoute.ReplaceMedia -> {
        // The Replace Media tool was unreachable for its whole life: pendingReplaceClipId was
        // never assigned and the picker never launched. Wire it to the selected visual clip.
        val clipId = when (val sel = selectedElement) {
          is SelectedTrackElement.Video -> sel.clipId
          is SelectedTrackElement.Overlay -> sel.clipId
          else -> null
        }
        if (clipId != null) {
          pendingReplaceClipId = clipId
          replaceMediaPickerLauncher.launch(
            androidx.activity.result.PickVisualMediaRequest(
              ActivityResultContracts.PickVisualMedia.ImageAndVideo
            )
          )
        } else {
          android.widget.Toast.makeText(
            context, "Select a video or photo clip on the timeline first",
            android.widget.Toast.LENGTH_SHORT
          ).show()
        }
      }
      is EditorToolRoute.Panel -> {
        isTextToolsOpen = false
        isEditToolsOpen = false
        viewModel.setActiveToolbarTab(if (activeTab == route.tab) null else route.tab)
      }
      EditorToolRoute.None -> {}
    }
  }

  Box(modifier = modifier.fillMaxSize()) {
    Scaffold(
      modifier = Modifier
        .fillMaxSize()
        .background(StudioDarkBg),
      containerColor = StudioDarkBg,
      contentWindowInsets = WindowInsets(0, 0, 0, 0),
      topBar = {
        EditorTopBar(
          activeResolution = activeResolution,
          exportState = exportState,
          canUndo = canUndo,
          canRedo = canRedo,
          isLayersOpen = isLayersOpen,
          onUndoClick = { viewModel.timelineEngine.undo() },
          onRedoClick = { viewModel.timelineEngine.redo() },
          onToggleLayers = { isLayersOpen = !isLayersOpen },
          onBackClick = {
            viewModel.saveCurrentProject()
            viewModel.navigateTo(AppScreen.HOME)
          },
          onExportClick = {
            if (exportState is com.example.engine.export.ExportState.Rendering) {
              // A render is running: the top-bar button (with its live mini ring) restores the
              // minimized floating progress overlay instead of starting another export.
              viewModel.restoreExportOverlay()
            } else {
              viewModel.saveCurrentProject()
              showExportSheet = true
            }
          }
        )
      }
  ) { padding ->
    BoxWithConstraints(
      modifier = Modifier
        .fillMaxSize()
        .padding(top = padding.calculateTopPadding())
    ) {
      val configuration = LocalConfiguration.current
      val screenHeight = configuration.screenHeightDp.dp
      val screenWidth = configuration.screenWidthDp.dp
      val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
      
      // The old filmstrip thumbnail band has been removed from the editor layout.
      // Reclaim that vertical space for the actual video preview instead of leaving a gap.
      // The cap keeps the timeline and playback controls usable on compact screens.
      // In portrait: Give maximum vertical space to video preview while reserving exact space for
      // Playback bar (~44dp), 3-track timeline (~214dp), and BottomToolbar (~72dp).
      // This pushes the timeline tracks down to sit flush above the bottom navigation bar and eliminates empty space.
      val timelineHeight = if (isLandscape) 150.dp else 214.dp
      // Text & Filter Tools expand to 45% screen height per user requirement, while other tool panels maintain 37% cap
      val isTextToolActive = activeTextToolModal != null || activeTab == EditorToolbarTab.TEXT
      val isFilterToolActive = activeTab == EditorToolbarTab.FILTERS ||
        activeTab == EditorToolbarTab.ADJUST ||
        activeTab == EditorToolbarTab.VIDEO_QUALITY
      val isTransitionToolActive = activeTab == EditorToolbarTab.TRANSITIONS
      // Motion Tracking renders its own bottom sheet at exactly 40% of the phone screen
      // (user spec); the container cap must sit above that so the fixed sheet is not coerced.
      val isTrackingToolActive = activeTab == EditorToolbarTab.MOTION_TRACKING
      val isEffectsToolActive = activeTab == EditorToolbarTab.EFFECTS ||
        activeTab == EditorToolbarTab.EFFECTS_VIDEO ||
        activeTab == EditorToolbarTab.EFFECTS_BODY ||
        activeTab == EditorToolbarTab.EFFECTS_PHOTO ||
        activeTab == EditorToolbarTab.EFFECTS_AI
      // Master Effects bottom sheets occupy ~40% of the editor height per the Effects spec.
      // Master Retouch gets 46% - the visual preset gallery (demo thumbnails + labels) needs
      // the extra headroom while the preview stays the dominant area.
      val isRetouchToolActive = activeTab == EditorToolbarTab.RETOUCH
      val isAudioEffectsToolActive = activeTab == EditorToolbarTab.AUDIO_EFFECTS
      val isCropToolActive = activeTab == EditorToolbarTab.CROP
      // AR Face Filters pairs a 3-column filter gallery with 5 transform sliders (+ optional mesh
      // reshape rows), the same anatomy as Filters / Motion Tracking; 37% clipped the sliders.
      val isArToolActive = activeTab == EditorToolbarTab.AR_EFFECTS
      val maxToolPanelHeight = when {
        // Audio Effects panel occupies ~45% of the editor height, per the tool's spec.
        isAudioEffectsToolActive -> maxHeight * 0.45f
        isTextToolActive || isFilterToolActive || isTransitionToolActive -> maxHeight * 0.45f
        isTrackingToolActive || isArToolActive -> maxHeight * 0.45f
        isRetouchToolActive -> maxHeight * 0.46f
        isEffectsToolActive || isCropToolActive -> maxHeight * 0.40f
        else -> maxHeight * 0.37f
      }
      val isTransitionsOpen = activeTab == EditorToolbarTab.TRANSITIONS
      val isStickersOpen = activeTab == EditorToolbarTab.STICKERS
      val responsiveSpacerHeight = 0.dp

      Column(
        modifier = Modifier
          .fillMaxSize()
      ) {
      // Missing Media Warning Bar
      if (missingMediaList.isNotEmpty()) {
        Surface(
          color = AmberAccent.copy(alpha = 0.2f),
          modifier = Modifier
            .fillMaxWidth()
            .clickable { showRelinkMediaDialog = true }
            .testTag("missing_media_alert_banner")
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
          ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
              Icon(Icons.Default.Warning, contentDescription = null, tint = AmberAccent, modifier = Modifier.size(16.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = "${missingMediaList.size} missing media clip${if (missingMediaList.size == 1) "" else "s"} detected",
                style = MaterialTheme.typography.bodySmall.copy(color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
              )
            }
            Button(
              onClick = { showRelinkMediaDialog = true },
              colors = ButtonDefaults.buttonColors(containerColor = AmberAccent, contentColor = Color.Black),
              shape = RoundedCornerShape(6.dp),
              contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
              modifier = Modifier
                .height(26.dp)
                .testTag("relink_media_banner_button")
            ) {
              Text("Relink", fontWeight = FontWeight.Bold, fontSize = 11.sp)
            }
          }
        }
      }

      // 1. VIDEO PREVIEW AREA (Fixed weight - will never shrink, keeps video screen prominent)
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .weight(1f)
          .background(Color.Black)
          .testTag("video_preview_container"),
        contentAlignment = Alignment.Center
      ) {
        VideoPreviewSurface(
          timeline = timeline,
          playheadState = playheadState,
          isPlaying = isPlaying,
          aspectRatio = aspectRatio,
          editorViewModel = viewModel,
          relightHandlesVisible = isRetouchToolActive,
          selectedElement = selectedElement,
          onSelectElement = { viewModel.timelineEngine.selectElement(it) },
          onUpdateOverlay = { viewModel.timelineEngine.updateOverlayClip(it) },
          onCropOverlayChanged = { clipId, crop -> viewModel.updateCropDraft(clipId, crop) },
          onUpdateText = { viewModel.timelineEngine.updateTextClip(it) },
          onUpdateSticker = { viewModel.timelineEngine.updateStickerClip(it) },
          // ONE undo transaction per whole drag / pinch / rotate gesture: the gesture engine
          // opens it on the first real movement and closes it when the fingers lift.
          onTransformStart = { viewModel.timelineEngine.beginElementTransformGesture() },
          onTransformEnd = { viewModel.timelineEngine.endElementTransformGesture() },
          onDeleteClip = { viewModel.timelineEngine.deleteClips(setOf(it)) },
          onDuplicateClip = { viewModel.timelineEngine.duplicateClips(setOf(it)) },
          onEditText = { clip ->
            viewModel.timelineEngine.selectElement(SelectedTrackElement.Text(clip.id))
            isTextToolsOpen = true
            activeTextToolModal = TextToolCategory.ADD_TEXT
          },
          player = previewPlayer,
          onGetOverlayPlayer = { clipId -> viewModel.playbackEngine.getOverlayPlayer(clipId) },
          overlayPlayerIds = overlayPlayerIds,
          onBindOverlaySurface = { clipId, view -> viewModel.playbackEngine.bindOverlaySurface(clipId, view) },
          liveLook = livePreviewLook,
          playbackEngine = viewModel.playbackEngine,
          showEffectPreviewLoading = viewModel.effectPreviewLoading.collectAsState().value,
          isPrimarySurface = true,
          onToggleFullscreen = { isFullscreenPreview = true },
          onAddMedia = safeLaunchMediaPicker,
          animationOverlayContent = {
            EditorAnimationPreviewOverlay(viewModel, playheadState, activeTab)
          },
          modifier = Modifier
            .fillMaxHeight(0.98f)
            .testTag("video_preview")
        )

        // Background-removal brush: while a restore/erase mode is armed, paint directly on the real
        // preview frame. Normalised coordinates land on the same pixels the compositor (and the
        // export) use, because both render the composition into this same frame-shaped rect.
        val cutoutBrushTool by viewModel.cutoutBrushTool.collectAsState()
        if (activeTab == EditorToolbarTab.AI_MATTING && cutoutBrushTool.isArmed) {
          val brushClip = viewModel.getSelectedCutoutClip()
          if (brushClip != null) {
            com.example.ui.components.CutoutBrushOverlay(
              tool = cutoutBrushTool,
              onStroke = { points ->
                viewModel.addCutoutBrushStroke(
                  clipId = brushClip.id,
                  points = points,
                  erase = cutoutBrushTool.mode == com.example.engine.ai.cutout.CutoutBrushTool.MODE_ERASE,
                  radius = cutoutBrushTool.radius,
                )
              },
              // Must sit on EXACTLY the preview canvas rect: same contain-size rule as the canvas
              // (previewCanvasSize), otherwise the brush lands off the pixels it paints.
              modifier = Modifier
                .previewCanvasSize(aspectRatio.ratio)
                .testTag("cutout_brush_overlay")
            )
          }
        }

        // Diagnostic trails/boxes only while the Motion Tracking panel is open.
        // Tracked stickers/text keep rendering through InteractiveTransformOverlay.
        if (trackingUiState.shouldShowDiagnostics(activeTab == EditorToolbarTab.MOTION_TRACKING)) {
          val activeTrackClip = viewModel.getSelectedVideoClip()
          // XC-02/TL-10: playhead read confined to the wrapper below.
          PlayheadMotionTrackingPreviewOverlay(
            playheadState = playheadState,
            uiState = trackingUiState,
            activeTrackClip = activeTrackClip,
            canvasAspect = aspectRatio.ratio,
            interactive = activeTab == EditorToolbarTab.MOTION_TRACKING,
            viewModel = viewModel,
            // Same contain-size rule as the preview canvas, for the same reason as the brush.
            modifier = Modifier
              .previewCanvasSize(aspectRatio.ratio)
              .testTag("motion_tracking_preview_overlay")
          )
        }

        // AR face filters, drawn on faces tracked by the face engine
        val activeArFilter by viewModel.activeArFilter.collectAsState()
        val showTrackingGrid by viewModel.showFaceMeshGrid.collectAsState()
        val arScale by viewModel.arFilterScale.collectAsState()
        val arOffsetX by viewModel.arFilterOffsetX.collectAsState()
        val arOffsetY by viewModel.arFilterOffsetY.collectAsState()
        val arRotation by viewModel.arFilterRotation.collectAsState()
        val arOpacity by viewModel.arFilterOpacity.collectAsState()

        val arApplied by viewModel.arApplied.collectAsState()
        // Once the filter is attached to the clip the GL compositor draws it (also on rotated /
        // flipped clips, and in the export), so the Canvas preview must not draw it a second time.
        val arClip = viewModel.arPreviewClip()
        val arAppliedInGl = activeArFilter != null && arApplied[arClip?.id]?.filterId == activeArFilter?.id
        val arPreviewFilter = if (arAppliedInGl) null else activeArFilter
        val arPreviewGrid = showTrackingGrid && !(arAppliedInGl && activeArFilter?.isMeshOverlay == true)

        if (arPreviewFilter != null || arPreviewGrid) {
          val upright = arClip != null && ((arClip.naturalRotation % 180) != 0)
          val rawW = (arClip?.width ?: 0).toFloat()
          val rawH = (arClip?.height ?: 0).toFloat()
          val arAspect = if (rawW > 0f && rawH > 0f) (if (upright) rawH / rawW else rawW / rawH) else 0f
          // XC-02/TL-10: playhead read confined to the wrapper below.
          PlayheadArPreviewOverlay(
            playheadState = playheadState,
            activeFilter = arPreviewFilter,
            showTrackingGrid = arPreviewGrid,
            scaleFactor = arScale,
            offsetYFactor = arOffsetY,
            offsetXFactor = arOffsetX,
            opacity = arOpacity,
            rotationDeg = arRotation,
            videoAspect = arAspect,
            flipHorizontal = arClip?.flipHorizontal == true,
            facesProvider = { viewModel.arPreviewFaces() },
            clip = arClip,
            modifier = Modifier.fillMaxSize()
          )
        }

        // Retouch preview overlay: face selection chips + selected-face boundary + compare badge.
        // Only while the Retouch panel is open; drawn OVER the preview only (never in the export).
        if (isRetouchToolActive) {
          val retouchClip = viewModel.getSelectedRetouchClip()
          if (retouchClip != null) {
            val selectedRetouchFace by viewModel.retouchSelectedFace.collectAsState()
            val retouchCompareClips by viewModel.retouchCompareClips.collectAsState()
            // XC-02/TL-10: playhead read confined to the wrapper below.
            PlayheadRetouchPreviewOverlay(
              playheadState = playheadState,
              viewModel = viewModel,
              clipId = retouchClip.id,
              selectedFaceKey = selectedRetouchFace,
              comparing = retouchClip.id in retouchCompareClips,
              modifier = Modifier.fillMaxSize()
            )
          }
        }
      }

      // 2. PLAYBACK CONTROLS BAR (Moved below video preview, scaled-up play button)
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .background(Color.Black)
          .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        // Left: Timecode Display (e.g. 00:04 / 00:12)
        // XC-02/TL-10: playhead read confined to the timecode composable below.
        PlayheadTimecodeText(
          playheadState = playheadState,
          totalDurationMs = timeline.totalDurationMs,
          style = MaterialTheme.typography.bodyMedium.copy(
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp
          ),
          modifier = Modifier.testTag("playback_timecode_display")
        )

        // Center: Step Back (⏮), Scaled-Up Play/Pause (⏯), Step Forward (⏭)
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
          IconButton(
            onClick = { viewModel.timelineEngine.stepBackwardOneFrame() },
            modifier = Modifier
              .size(36.dp)
              .testTag("playback_step_backward")
          ) {
            Icon(
              imageVector = Icons.Default.SkipPrevious,
              contentDescription = "Previous Frame",
              tint = Color.White,
              modifier = Modifier.size(24.dp)
            )
          }

          // Scaled Up Play/Pause Button with Cyan Ring Accent
          IconButton(
            onClick = { viewModel.timelineEngine.togglePlayPause() },
            modifier = Modifier
              .size(52.dp)
              .clip(CircleShape)
              .background(Color.Black)
              .border(2.5.dp, CyanAccent, CircleShape)
              .testTag("playback_play_pause")
          ) {
            Icon(
              imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
              contentDescription = if (isPlaying) "Pause" else "Play",
              tint = Color.White,
              modifier = Modifier.size(30.dp)
            )
          }

          IconButton(
            onClick = { viewModel.timelineEngine.stepForwardOneFrame() },
            modifier = Modifier
              .size(36.dp)
              .testTag("playback_step_forward")
          ) {
            Icon(
              imageVector = Icons.Default.SkipNext,
              contentDescription = "Next Frame",
              tint = Color.White,
              modifier = Modifier.size(24.dp)
            )
          }
        }

        Row(
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          // Above media track: Add Media button (White plus, Blue color)
          Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFF0080FF),
            modifier = Modifier
              .clickable { safeLaunchMediaPicker() }
              .testTag("above_media_track_add_btn")
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
              Icon(
                imageVector = Icons.Default.Add,
                contentDescription = "Add Media",
                tint = Color.White,
                modifier = Modifier.size(16.dp)
              )
              Text(
                text = "Add Media",
                style = MaterialTheme.typography.labelSmall.copy(
                  color = Color.White,
                  fontWeight = FontWeight.Bold,
                  fontSize = 11.5.sp
                )
              )
            }
          }
        }
      }

      // Responsive spacing between video preview and timeline
      Spacer(modifier = Modifier.height(responsiveSpacerHeight))

      // 1. DEFAULT EDITOR VIEW: Multi-track Timeline + Floating Bottom Navigation Bar
      // Kept at a stable, fixed height in the base Column so the Video Preview above it NEVER jerks or zooms!
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .wrapContentHeight()
      ) {
            // 2. TIMELINE WRAPPER (Fixed height allocated for editing)
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .height(timelineHeight)
            ) {
              var multiTrackZoom by remember { mutableFloatStateOf(1.0f) }

              Column(modifier = Modifier.fillMaxSize()) {
                if (draggedTransitionType != null) {
                  Surface(
                    modifier = Modifier
                      .fillMaxWidth()
                      .padding(horizontal = 12.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = PurpleAccent.copy(alpha = 0.95f),
                    border = BorderStroke(1.dp, Color.White)
                  ) {
                    Row(
                      modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                      horizontalArrangement = Arrangement.SpaceBetween,
                      verticalAlignment = Alignment.CenterVertically
                    ) {
                      Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Transform, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                          text = "Dragging \"${draggedTransitionType?.displayName}\" ➔ Tap any Cut diamond on timeline",
                          style = MaterialTheme.typography.bodySmall.copy(color = Color.White, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                        )
                      }
                      IconButton(
                        onClick = { draggedTransitionType = null },
                        modifier = Modifier.size(20.dp)
                      ) {
                        Icon(Icons.Default.Close, contentDescription = "Cancel Drag", tint = Color.White, modifier = Modifier.size(14.dp))
                      }
                    }
                  }
                }

                Box(
                  modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                ) {
                  PlayheadMultiTrackTimeline(
                    playheadState = playheadState,
                    viewModel = viewModel,
                    timeline = timeline,
                    zoom = multiTrackZoom,
                    selectedElement = selectedElement,
                    selectedClipIds = selectedClipIds,
                    isMultiSelectMode = isMultiSelectMode,
                    snapIndicatorMs = snapIndicatorMs,
                    isPlaying = isPlaying,
                    fps = timelineFps,
                    isFrameSnapping = isFrameSnapping,
                    isTracksSyncEnabled = isTracksSyncEnabled,
                    selectedKeyframeIds = selectedKeyframeIds,
                    onZoomChange = { multiTrackZoom = it },
                    onAddMedia = safeLaunchMediaPicker,
                    onAddOverlay = safeLaunchOverlayPicker,
                    modifier = Modifier.fillMaxSize()
                  )
                }
              }
            } // End of timeline Box

        // Bottom Navigation Bar is displayed at the bottom of the screen in normal editor mode
        EditorBottomToolbar(
          tools = editorTools,
          activeTab = activeTab,
          isEditToolsOpen = isEditToolsOpen,
          isTextToolsOpen = isTextToolsOpen,
          activeTextToolModal = activeTextToolModal,
          selectedElement = selectedElement,
          onOpenEditTools = {
            isEditToolsOpen = true
            isTextToolsOpen = false
          },
          onCloseEditTools = {
            isEditToolsOpen = false
            viewModel.timelineEngine.clearSelection()
          },
          onSelectTextTool = { tool ->
            // Picking "Add Text" from the bottom bar must always start a NEW text clip.
            // Clearing the active selection prevents AddTextPanel from binding to an
            // already-selected clip and overwriting it instead of spawning a new track.
            if (tool == TextToolCategory.ADD_TEXT) {
              viewModel.timelineEngine.selectElement(SelectedTrackElement.None)
            }
            activeTextToolModal = tool
          },
          onCloseTextTools = {
            isTextToolsOpen = false
            activeTextToolModal = null
          },
          onToolClick = handleToolClick,
          onMoreClick = { showMoreToolsDialog = true },
          onOpenOpacityDialog = { showOpacityDialog = true },
          onAddOverlay = safeLaunchOverlayPicker,
          viewModel = viewModel
        )
      } // End of Column (Timeline + Bottom Navigation Bar)

      // HIDDEN SIDEBAR (Old layers panel - keep code but hide: 0% width, takes no space)
      Box(
        modifier = Modifier
          .size(0.dp)
          .testTag("layers_panel")
      )
    } // End of base Column (Video Preview, Controls, Timeline, Tool Bar)

    // 2. UNIFIED BOTTOM TOOLS CONTAINER (MAXIMUM 37% SCREEN HEIGHT)
    // Master constraint: Under NO condition does any bottom tool panel exceed 37% of available editor height.
    // Seamless tool switching without flicker, preview freeze, or container recreation.
    val isAnyToolPanelOpen = activeTab != null || activeTextToolModal != null

    AnimatedVisibility(
      visible = isAnyToolPanelOpen,
      enter = slideInVertically(initialOffsetY = { it }, animationSpec = tween(260, easing = FastOutSlowInEasing)) +
        fadeIn(animationSpec = tween(180)),
      exit = slideOutVertically(targetOffsetY = { it }, animationSpec = tween(220, easing = FastOutSlowInEasing)) +
        fadeOut(animationSpec = tween(160)),
      modifier = Modifier
        .fillMaxWidth()
        .wrapContentHeight()
        .heightIn(max = maxToolPanelHeight)
        .align(Alignment.BottomCenter)
    ) {
      Surface(
        color = StudioSurface,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        tonalElevation = 8.dp,
        shadowElevation = 16.dp,
        border = BorderStroke(1.dp, Color(0xFF1E283E)),
        modifier = Modifier
          .fillMaxWidth()
          .wrapContentHeight()
          .heightIn(max = maxToolPanelHeight)
          .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null
          ) {} // Consume touch events so timeline underneath isn't touched accidentally
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .wrapContentHeight()
            .heightIn(max = maxToolPanelHeight)
            .navigationBarsPadding()
            // IME insets (Body Effects panel UI fix, rev 2): the app is edge-to-edge
            // (enableEdgeToEdge), so the window does not resize for the keyboard, and the
            // tool sheet must consume the IME insets itself or the keyboard simply covers it.
            // imePadding lifts the sheet above the keyboard with the animated inset, keeps
            // the search field visible while typing, and is a no-op for every panel while
            // the keyboard is closed. Nav-bar insets are consumed first, so the two paddings
            // never double-count.
            .imePadding()
        ) {
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .wrapContentHeight()
              .heightIn(max = maxToolPanelHeight)
          ) {
            when {
              activeTextToolModal != null -> {
                when (activeTextToolModal) {
                  TextToolCategory.AUTO_CAPTIONS -> AutoCaptionsPanel(
                    viewModel = viewModel,
                    onClose = { activeTextToolModal = null }
                  )
                  TextToolCategory.ADD_TEXT -> AddTextPanel(
                    viewModel = viewModel,
                    onClose = { activeTextToolModal = null }
                  )
                  TextToolCategory.TEXT_TEMPLATES -> TextTemplatesBrowserPanel(
                    viewModel = viewModel,
                    onClose = { activeTextToolModal = null },
                    onApplyTemplate = { tmpl ->
                      val newId = java.util.UUID.randomUUID().toString()
                      val newClip = tmpl.templateClip.copy(
                        id = newId,
                        timelineStartMs = playheadState.value.coerceAtLeast(0L),
                        durationMs = 3000L
                      )
                      viewModel.timelineEngine.addTextClipObject(newClip)
                      activeTextToolModal = null
                    }
                  )
                  null -> {}
                }
              }
              activeTab == EditorToolbarTab.FILTERS -> {
                com.example.ui.components.filter.FilterToolsPanel(
                  viewModel = viewModel,
                  modifier = Modifier.fillMaxWidth().height(maxToolPanelHeight),
                  initialTab = com.example.ui.components.filter.FilterToolsTab.FILTERS,
                  onClose = { viewModel.flushLiveLook(); viewModel.setActiveToolbarTab(null) }
                )
              }
              activeTab == EditorToolbarTab.ADJUST -> {
                com.example.ui.components.filter.FilterToolsPanel(
                  viewModel = viewModel,
                  modifier = Modifier.fillMaxWidth().height(maxToolPanelHeight),
                  initialTab = com.example.ui.components.filter.FilterToolsTab.ADJUST,
                  onClose = { viewModel.flushLiveLook(); viewModel.setActiveToolbarTab(null) }
                )
              }
              activeTab == EditorToolbarTab.TRANSITIONS -> {
                TransitionsPanel(
                  viewModel = viewModel,
                  onClose = { viewModel.setActiveToolbarTab(null) },
                  onStartDragTransition = { draggedTransitionType = it },
                  modifier = Modifier.fillMaxWidth().height(maxToolPanelHeight)
                )
              }
              activeTab == EditorToolbarTab.STICKERS -> {
                com.example.ui.components.stickers.StickersToolPanel(
                  viewModel = viewModel,
                  onClose = { viewModel.setActiveToolbarTab(null) }
                )
              }
              activeTab == EditorToolbarTab.MOTION_TRACKING -> {
                com.example.ui.components.tracking.MotionTrackingPanel(
                  viewModel = viewModel,
                  onClose = { viewModel.setActiveToolbarTab(null) }
                )
              }
              activeTab == EditorToolbarTab.SMART -> {
                com.example.ui.components.SmartToolsPanel(
                  viewModel = viewModel,
                  modifier = Modifier.fillMaxWidth().height(maxToolPanelHeight),
                  onClose = { viewModel.setActiveToolbarTab(null) }
                )
              }
              activeTab == EditorToolbarTab.RETOUCH -> com.example.ui.components.retouch.RetouchPanel(
                viewModel = viewModel,
                modifier = Modifier.fillMaxWidth().height(maxToolPanelHeight),
                onClose = { viewModel.setActiveToolbarTab(null) },
              )
              activeTab == EditorToolbarTab.AR_EFFECTS -> {
                com.example.ui.components.ar.ArEffectSelectorPanel(
                  viewModel = viewModel,
                  onClose = { viewModel.setActiveToolbarTab(null) }
                )
              }
              activeTab == EditorToolbarTab.MEDIA -> MediaImportPanel(
                viewModel = viewModel,
                onDismiss = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.OVERLAY -> OverlayPanel(
                viewModel = viewModel,
                onDismiss = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.EDIT -> EditToolPanel(viewModel)
              activeTab == EditorToolbarTab.FLIP -> com.example.ui.components.flip.FlipToolPanel(
                viewModel = viewModel,
                modifier = Modifier.fillMaxWidth().height(maxToolPanelHeight),
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.CROP -> com.example.ui.components.crop.CropToolPanel(
                viewModel = viewModel,
                modifier = Modifier.fillMaxWidth().height(maxToolPanelHeight),
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.TRIM -> VideoTrimmingToolPanel(
                viewModel = viewModel,
                onDismiss = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.SPEED -> com.example.ui.components.SpeedCurveToolPanel(
                viewModel = viewModel,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.COLOR_GRADE -> com.example.ui.components.ColorGradePanel(
                viewModel = viewModel,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.MASK -> com.example.ui.components.MaskAndBlendToolPanel(
                viewModel = viewModel,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.AI -> com.example.ui.components.AiSuiteToolPanel(
                viewModel = viewModel,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.AI_MATTING -> com.example.ui.components.AiMattingToolPanel(
                viewModel = viewModel,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              // ---- Master Effects: category navigation + the four category panels. Only one is
              // ---- ever mounted because they are branches of the single activeToolbarTab state.
              activeTab == EditorToolbarTab.EFFECTS -> com.example.ui.components.effects.EffectsCategoryNavPanel(
                viewModel = viewModel,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.EFFECTS_VIDEO -> com.example.ui.components.effects.EffectsLibraryPanel(
                viewModel = viewModel,
                category = com.example.engine.effects.master.MasterEffectCategory.VIDEO,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.EFFECTS_BODY -> com.example.ui.components.effects.EffectsLibraryPanel(
                viewModel = viewModel,
                category = com.example.engine.effects.master.MasterEffectCategory.BODY,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.EFFECTS_PHOTO -> com.example.ui.components.effects.EffectsLibraryPanel(
                viewModel = viewModel,
                category = com.example.engine.effects.master.MasterEffectCategory.PHOTO,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.EFFECTS_AI -> com.example.ui.components.effects.EffectsLibraryPanel(
                viewModel = viewModel,
                category = com.example.engine.effects.master.MasterEffectCategory.AI,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.TEXT -> {
                AddTextPanel(
                  viewModel = viewModel,
                  onClose = { viewModel.setActiveToolbarTab(null) }
                )
              }
              activeTab == EditorToolbarTab.ELEMENTS -> com.example.ui.components.elements.ElementsToolPanel(
                viewModel = viewModel,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.AUDIO -> com.example.ui.components.audio.AudioToolsContainerPanel(
                viewModel = viewModel,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.VOLUME -> VolumeToolPanel(viewModel)
              activeTab == EditorToolbarTab.AUDIO_EFFECTS -> com.example.ui.components.audio.effects.AudioEffectsPanel(
                viewModel = viewModel,
                modifier = Modifier
                  .fillMaxWidth()
                  .height(maxToolPanelHeight),
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.CHROMA -> ChromaKeyPanel(viewModel)
              activeTab == EditorToolbarTab.CANVAS -> CanvasPanel(viewModel)
              activeTab == EditorToolbarTab.VIDEO_QUALITY -> {
                com.example.ui.components.filter.FilterToolsPanel(
                  viewModel = viewModel,
                  modifier = Modifier.fillMaxWidth().height(maxToolPanelHeight),
                  initialTab = com.example.ui.components.filter.FilterToolsTab.VIDEO_QUALITY,
                  onClose = { viewModel.flushLiveLook(); viewModel.setActiveToolbarTab(null) }
                )
              }
              activeTab == EditorToolbarTab.BACKGROUND -> BackgroundToolPanel(viewModel)
              activeTab == EditorToolbarTab.ANIMATIONS -> AnimationsToolPanel(
                viewModel = viewModel,
                initialIsAdvanced = false,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.REVERSE -> com.example.ui.components.reverse.ReverseToolPanel(
                viewModel = viewModel,
                modifier = Modifier.fillMaxWidth().height(maxToolPanelHeight),
                onClose = { viewModel.dismissReverseStatus(); viewModel.setActiveToolbarTab(null) }
              )
              activeTab == EditorToolbarTab.ADVANCED_ANIMATION -> AnimationsToolPanel(
                viewModel = viewModel,
                initialIsAdvanced = true,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              // Keyframes: the original Advanced Animation Keyframes panel, opened from the bottom toolbar.
              activeTab == EditorToolbarTab.KEYFRAMES -> AnimationsToolPanel(
                viewModel = viewModel,
                initialIsAdvanced = true,
                keyframesOnly = true,
                onClose = { viewModel.setActiveToolbarTab(null) }
              )
              else -> {}
            }
          }
        }
      }
    } // End of Unified AnimatedVisibility

    // 3. Floating Layers panel - anchored to the TOP of the editor content, i.e. directly under
    // the header. It is drawn in this Box (which sits below the Scaffold's top bar), overlays the
    // preview / playback / timeline instead of taking layout space, and is bounded in height so
    // it can never push them. Closing is available here and from the header button.
    AnimatedVisibility(
      visible = isLayersOpen,
      enter = fadeIn() + expandVertically(expandFrom = Alignment.Top),
      exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Top),
      modifier = Modifier.align(Alignment.TopStart)
    ) {
      val projectLayers = remember(timeline) {
        com.example.engine.layers.LayerOrdering.buildLayers(timeline)
      }
      com.example.ui.components.layers.LayersPanel(
        layers = projectLayers,
        selectedLayerId = selectedElement.clipIdOrNull,
        canMoveLayer = viewModel.timelineEngine::isLayerReorderable,
        selectedLayerReorderable = selectedElement.clipIdOrNull?.let {
          viewModel.timelineEngine.isLayerReorderable(it)
        } == true,
        onSelectLayer = { id ->
          // Selecting from the panel goes through the SAME engine selection the timeline uses,
          // so the preview handles and the bottom tool panels follow the layer the user picked.
          com.example.engine.layers.LayerSelection.elementFor(
            viewModel.timelineEngine.timeline.value, id
          )?.let { viewModel.timelineEngine.selectElement(it) }
        },
        onToggleVisibility = { viewModel.timelineEngine.toggleClipHide(it) },
        onToggleLock = { viewModel.timelineEngine.toggleClipLock(it) },
        onMoveLayer = { id, targetId -> viewModel.timelineEngine.moveLayerToLayer(id, targetId) },
        onBringToFront = { viewModel.timelineEngine.bringLayerToFront(it) },
        onSendToBack = { viewModel.timelineEngine.sendLayerToBack(it) },
        onBringForward = { viewModel.timelineEngine.bringLayerForward(it) },
        onSendBackward = { viewModel.timelineEngine.sendLayerBackward(it) },
        onDragStart = { viewModel.timelineEngine.beginLayerReorderGesture() },
        // Commits one undo entry for the whole drag (the engine returns whether anything
        // changed; the panel only needs the side effect).
        onDragEnd = { viewModel.timelineEngine.endLayerReorderGesture() },
        onClose = { isLayersOpen = false },
        // No .align() here: AnimatedVisibility content is not a BoxScope. The
        // AnimatedVisibility itself is aligned TopStart above, which anchors the panel.
        modifier = Modifier.padding(top = 8.dp, start = 10.dp, end = 10.dp)
      )
    }

    // 4. Floating Tracking Tools Progress Indicator - single shared circular progress overlay
    // for Object/Face/Body Detection & Tracking. Never resizes or shifts preview, timeline, or
    // tool panels, and stays inside visible boundaries across portrait & landscape layouts.
    com.example.ui.components.tracking.TrackingFloatingProgressIndicator(
      state = trackingProgressState,
      compact = isLandscape || maxHeight < 540.dp,
      modifier = Modifier
        .align(if (isLandscape) Alignment.TopEnd else Alignment.TopCenter)
        .displayCutoutPadding()
        .padding(
          top = if (isLandscape) 10.dp else 14.dp,
          start = 14.dp,
          end = 14.dp
        )
    )
  }
}

  if (showDrawingDialog) {
    DrawToolPanel(
      viewModel = viewModel,
      onDismiss = { showDrawingDialog = false }
    )
  }

  // Speed Dialog
  if (showSpeedDialog) {
    val activeSpeed = (selectedElement as? SelectedTrackElement.Video)?.let { sel ->
      timeline.videoClips.find { it.id == sel.clipId }?.speed
    } ?: 1.0f
    ClipSpeedDialog(
      currentSpeed = activeSpeed,
      onDismiss = { showSpeedDialog = false },
      onConfirm = { newSpeed ->
        viewModel.timelineEngine.setClipSpeed(speed = newSpeed)
        showSpeedDialog = false
      }
    )
  }

  // Rename Dialog
  if (showRenameDialog) {
    com.example.ui.components.RenameProjectDialog(
      currentName = projectName,
      onDismiss = { showRenameDialog = false },
      onConfirm = { newName ->
        viewModel.renameProject(viewModel.activeProjectId.value, newName)
        showRenameDialog = false
      }
    )
  }

  // Relink Missing Media Dialog
  if (showRelinkMediaDialog) {
    com.example.ui.components.RelinkMediaDialog(
      missingItems = missingMediaList,
      onDismiss = { showRelinkMediaDialog = false },
      onRelink = { clipId, newUri ->
        viewModel.relinkMedia(clipId, newUri)
      }
    )
  }

  // Project Settings Dialog
  if (showProjectSettingsDialog) {
    com.example.ui.components.ProjectSettingsDialog(
      projectName = projectName,
      currentAspectRatio = aspectRatio,
      currentResolution = activeResolution,
      currentFps = activeFps,
      currentSampleRate = activeSampleRate,
      currentCanvasColor = activeCanvasColor,
      totalDurationMs = timeline.totalDurationMs,
      onDismiss = { showProjectSettingsDialog = false },
      onSaveSettings = { aspect, res, fps, sampleRate, canvasColor ->
        viewModel.updateProjectSettings(aspect, res, fps, sampleRate, canvasColor)
      }
    )
  }

  // More Tools Dialog
  if (showMoreToolsDialog) {
    MoreToolsDialog(
      tools = editorTools,
      onDismiss = { showMoreToolsDialog = false },
      onSelectTool = { tool ->
        showMoreToolsDialog = false
        handleToolClick(tool)
      }
    )
  }

  // Clip Opacity Dialog
  if (showOpacityDialog) {
    val targetClipId = when (selectedElement) {
      is SelectedTrackElement.Video -> (selectedElement as SelectedTrackElement.Video).clipId
      is SelectedTrackElement.Overlay -> (selectedElement as SelectedTrackElement.Overlay).clipId
      else -> timeline.videoClips.firstOrNull()?.id
    }
    val currentOpacity = timeline.videoClips.find { it.id == targetClipId }?.opacity
      ?: timeline.overlayClips.find { it.id == targetClipId }?.opacity
      ?: 1.0f
    var opacityVal by remember(targetClipId, currentOpacity) { mutableFloatStateOf(currentOpacity) }

    AlertDialog(
      onDismissRequest = { showOpacityDialog = false },
      containerColor = Color(0xFF0F1523),
      title = {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Default.Opacity, contentDescription = null, tint = CyanAccent)
            Text("Clip Opacity", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
          }
          IconButton(onClick = { showOpacityDialog = false }) {
            Icon(Icons.Default.Close, contentDescription = "Close", tint = TextSecondary)
          }
        }
      },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Transparency Level", color = TextSecondary, fontSize = 13.sp)
            Text("${(opacityVal * 100).toInt()}%", color = CyanAccent, fontWeight = FontWeight.Bold)
          }
          Slider(
            value = opacityVal,
            onValueChange = {
              opacityVal = it
              viewModel.timelineEngine.setClipOpacity(targetClipId, it)
            },
            valueRange = 0f..1f,
            colors = SliderDefaults.colors(
              thumbColor = CyanAccent,
              activeTrackColor = CyanAccent,
              inactiveTrackColor = StudioBorder
            ),
            modifier = Modifier.testTag("opacity_slider")
          )
        }
      },
      confirmButton = {
        Button(
          onClick = { showOpacityDialog = false },
          colors = ButtonDefaults.buttonColors(containerColor = CyanAccent)
        ) {
          Text("Done", color = Color.Black, fontWeight = FontWeight.Bold)
        }
      }
    )
  }

  // Immersive Fullscreen Video Preview Dialog
  if (isFullscreenPreview) {
    Dialog(
      onDismissRequest = { isFullscreenPreview = false },
      properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .background(Color.Black)
      ) {
        VideoPreviewSurface(
          timeline = timeline,
          playheadState = playheadState,
          isPlaying = isPlaying,
          aspectRatio = aspectRatio,
          selectedElement = selectedElement,
          onSelectElement = { viewModel.timelineEngine.selectElement(it) },
          onUpdateOverlay = { viewModel.timelineEngine.updateOverlayClip(it) },
          onUpdateText = { viewModel.timelineEngine.updateTextClip(it) },
          onUpdateSticker = { viewModel.timelineEngine.updateStickerClip(it) },
          onTransformStart = { viewModel.timelineEngine.beginElementTransformGesture() },
          onTransformEnd = { viewModel.timelineEngine.endElementTransformGesture() },
          onDeleteClip = { viewModel.timelineEngine.deleteClips(setOf(it)) },
          onDuplicateClip = { viewModel.timelineEngine.duplicateClips(setOf(it)) },
          onEditText = { clip ->
            isFullscreenPreview = false
            viewModel.timelineEngine.selectElement(SelectedTrackElement.Text(clip.id))
            isTextToolsOpen = true
            activeTextToolModal = TextToolCategory.ADD_TEXT
          },
          player = previewPlayer,
          onGetOverlayPlayer = { clipId -> viewModel.playbackEngine.getOverlayPlayer(clipId) },
          overlayPlayerIds = overlayPlayerIds,
          onBindOverlaySurface = { clipId, view -> viewModel.playbackEngine.bindOverlaySurface(clipId, view) },
          liveLook = livePreviewLook,
          playbackEngine = viewModel.playbackEngine,
          showEffectPreviewLoading = viewModel.effectPreviewLoading.collectAsState().value,
          isPrimarySurface = false,
          onToggleFullscreen = { isFullscreenPreview = false },
          onAddMedia = safeLaunchMediaPicker,
          animationOverlayContent = {
            EditorAnimationPreviewOverlay(viewModel, playheadState, activeTab)
          },
          modifier = Modifier.fillMaxSize()
        )

        if (trackingUiState.shouldShowDiagnostics(activeTab == EditorToolbarTab.MOTION_TRACKING)) {
          val activeTrackClip = viewModel.getSelectedVideoClip()
          // XC-02/TL-10: playhead read confined to the wrapper below.
          PlayheadMotionTrackingPreviewOverlay(
            playheadState = playheadState,
            uiState = trackingUiState,
            activeTrackClip = activeTrackClip,
            canvasAspect = aspectRatio.ratio,
            interactive = activeTab == EditorToolbarTab.MOTION_TRACKING,
            viewModel = viewModel,
            modifier = Modifier.fillMaxSize()
          )
        }

        // Top bar overlay
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .align(Alignment.TopCenter)
            .statusBarsPadding()
            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.85f), Color.Transparent)))
            .padding(horizontal = 16.dp, vertical = 12.dp),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically
        ) {
          IconButton(
            onClick = { isFullscreenPreview = false },
            modifier = Modifier
              .size(40.dp)
              .background(Color.Black.copy(alpha = 0.6f), CircleShape)
          ) {
            Icon(Icons.Default.Close, contentDescription = "Close Fullscreen", tint = Color.White)
          }

          Text(
            text = projectName,
            style = MaterialTheme.typography.titleMedium.copy(
              color = Color.White,
              fontWeight = FontWeight.Bold
            )
          )

          // XC-02/TL-10: playhead read confined to the timecode composable below.
          PlayheadTimecodeText(
            playheadState = playheadState,
            totalDurationMs = timeline.totalDurationMs,
            style = MaterialTheme.typography.labelMedium.copy(
              color = CyanAccent,
              fontWeight = FontWeight.Bold
            ),
            currentFormatter = ::formatDuration
          )
        }

        // Bottom playback bar overlay
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f))))
            .padding(horizontal = 24.dp, vertical = 18.dp),
          horizontalArrangement = Arrangement.Center,
          verticalAlignment = Alignment.CenterVertically
        ) {
          IconButton(
            onClick = { viewModel.timelineEngine.stepBackwardOneFrame() },
            modifier = Modifier.size(44.dp)
          ) {
            Icon(Icons.Default.SkipPrevious, contentDescription = "-1 Frame", tint = Color.White, modifier = Modifier.size(28.dp))
          }
          Spacer(modifier = Modifier.width(20.dp))
          IconButton(
            onClick = { viewModel.timelineEngine.togglePlayPause() },
            modifier = Modifier
              .size(54.dp)
              .clip(CircleShape)
              .background(CyanAccent)
          ) {
            Icon(
              if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
              contentDescription = "Play/Pause",
              tint = Color.Black,
              modifier = Modifier.size(32.dp)
            )
          }
          Spacer(modifier = Modifier.width(20.dp))
          IconButton(
            onClick = { viewModel.timelineEngine.stepForwardOneFrame() },
            modifier = Modifier.size(44.dp)
          ) {
            Icon(Icons.Default.SkipNext, contentDescription = "+1 Frame", tint = Color.White, modifier = Modifier.size(28.dp))
          }
        }
      }
    }

  }

  // The ONE floating Auto Captions generation progress overlay (app icon center, real
  // progress ring, % underneath). State comes from the ViewModel's single-source-of-truth
  // flow, so repeated clicks cannot spawn duplicates and the card disappears automatically
  // when the run completes, fails or is cancelled. Rendered as a direct child of the root
  // Box (after the Scaffold) so it floats above the whole editor screen without taking
  // part in the Scaffold's content layout.
  val autoCaptionsIndicatorState = viewModel.autoCaptionsIndicator.collectAsState().value
  AutoCaptionsFloatingProgress(state = autoCaptionsIndicatorState, onDismissFailure = viewModel::dismissAutoCaptionsFailure)

  // Export redesign: the 50%-height Export Settings bottom sheet (opened by the top-bar Export
  // button / the Export tool route) and the floating export progress overlay that takes over
  // the screen from the moment Export Now starts the real pipeline until Done / Retry / Close.
  // Mounted HERE, in the root editor Box scope, where `viewModel` and the sheet-visibility
  // state live - the redesign had appended these to VideoPreviewSurface, whose scope has
  // neither (main did not compile).
  com.example.ui.components.export.ExportSettingsSheet(
    viewModel = viewModel,
    visible = showExportSheet,
    onDismiss = { showExportSheet = false },
    modifier = Modifier.fillMaxSize()
  )
  com.example.ui.components.export.FloatingExportProgressOverlay(
    viewModel = viewModel,
    modifier = Modifier.fillMaxSize()
  )
}
}

// --- XC-02/TL-10: minimal-scope playhead consumers -------------------------------------------
// EditorScreen's root collects the playhead State but never reads it at root scope. Each leaf
// composable below is the only place that reads it, so per-frame clock ticks recompose just
// the smallest subtree that renders the new time instead of the whole editor screen.

/** Timecode text bound to the playhead; formatters/styles are passed in to keep each mount's exact visuals. */
@Composable
private fun PlayheadTimecodeText(
  playheadState: State<Long>,
  totalDurationMs: Long,
  style: androidx.compose.ui.text.TextStyle,
  modifier: Modifier = Modifier,
  currentFormatter: (Long) -> String = ::formatDurationShort
) {
  val currentPosMs = playheadState.value
  Text(
    text = "${currentFormatter(currentPosMs)} / ${formatDurationShort(totalDurationMs)}",
    style = style,
    modifier = modifier
  )
}

/** Motion-tracking diagnostics overlay; the playhead read is confined to this wrapper. */
@Composable
private fun PlayheadMotionTrackingPreviewOverlay(
  playheadState: State<Long>,
  uiState: com.example.engine.ai.MotionTrackingUiState,
  activeTrackClip: VideoClip?,
  canvasAspect: Float,
  interactive: Boolean,
  viewModel: StudioViewModel,
  modifier: Modifier = Modifier
) {
  val currentPosMs = playheadState.value
  com.example.ui.components.tracking.MotionTrackingPreviewOverlay(
    uiState = uiState,
    sourceTimeUs = (activeTrackClip?.timelineToSourceMs(currentPosMs) ?: currentPosMs) * 1000L,
    videoWidth = activeTrackClip?.width ?: 0,
    videoHeight = activeTrackClip?.height ?: 0,
    naturalRotation = activeTrackClip?.naturalRotation ?: 0,
    canvasAspect = canvasAspect,
    interactive = interactive,
    onUpdateRegion = { viewModel.updateTrackingRegion(it) },
    onSelectDetection = { viewModel.selectLiveDetection(it) },
    onAttach = { viewModel.attachTrackingToLayer(it) },
    modifier = modifier
  )
}

/** AR face-filter preview overlay; the playhead read is confined to this wrapper. */
@Composable
private fun PlayheadArPreviewOverlay(
  playheadState: State<Long>,
  activeFilter: com.example.ui.components.ar.ArFilterItem?,
  showTrackingGrid: Boolean,
  scaleFactor: Float,
  offsetYFactor: Float,
  offsetXFactor: Float,
  opacity: Float,
  rotationDeg: Float,
  videoAspect: Float,
  flipHorizontal: Boolean,
  facesProvider: () -> List<com.ahstudio.face.core.TrackedFace>,
  clip: VideoClip?,
  modifier: Modifier = Modifier
) {
  val currentPosMs = playheadState.value
  com.example.ui.components.ar.ArOverlayPreviewOverlay(
    activeFilter = activeFilter,
    showTrackingGrid = showTrackingGrid,
    scaleFactor = scaleFactor,
    offsetYFactor = offsetYFactor,
    opacity = opacity,
    offsetXFactor = offsetXFactor,
    rotationDeg = rotationDeg,
    positionMs = currentPosMs,
    videoAspect = videoAspect,
    flipHorizontal = flipHorizontal,
    facesProvider = facesProvider,
    clip = clip,
    modifier = modifier
  )
}

/** Retouch preview overlay; the playhead read is confined to this wrapper. */
@Composable
private fun PlayheadRetouchPreviewOverlay(
  playheadState: State<Long>,
  viewModel: StudioViewModel,
  clipId: String,
  selectedFaceKey: String,
  comparing: Boolean,
  modifier: Modifier = Modifier
) {
  val currentPosMs = playheadState.value
  com.example.ui.components.retouch.RetouchPreviewOverlay(
    viewModel = viewModel,
    clipId = clipId,
    positionMs = currentPosMs,
    selectedFaceKey = selectedFaceKey,
    comparing = comparing,
    onSelectFace = { viewModel.selectRetouchFace(it) },
    modifier = modifier
  )
}

/**
 * The multi-track timeline mounted with the playhead read at THIS scope instead of the editor
 * root: per-frame clock ticks recompose only the timeline subtree (XC-02/TL-10). All gesture
 * callbacks are the same viewModel forwards the previous inline call made.
 */
@Composable
private fun PlayheadMultiTrackTimeline(
  playheadState: State<Long>,
  viewModel: StudioViewModel,
  timeline: Timeline,
  zoom: Float,
  selectedElement: SelectedTrackElement,
  selectedClipIds: Set<String>,
  isMultiSelectMode: Boolean,
  snapIndicatorMs: Long?,
  isPlaying: Boolean,
  fps: Int,
  isFrameSnapping: Boolean,
  isTracksSyncEnabled: Boolean,
  selectedKeyframeIds: Set<String>,
  onZoomChange: (Float) -> Unit,
  onAddMedia: () -> Unit,
  onAddOverlay: () -> Unit,
  modifier: Modifier = Modifier
) {
  // The single per-frame read of this subtree (XC-02/TL-10).
  val currentPosMs = playheadState.value
  com.example.ui.components.timeline.MultiTrackTimeline(
    timeline = timeline,
    currentPosMs = currentPosMs,
    zoom = zoom,
    selectedElement = selectedElement,
    selectedClipIds = selectedClipIds,
    isMultiSelectMode = isMultiSelectMode,
    snapIndicatorMs = snapIndicatorMs,
    onSeek = { targetMs ->
      viewModel.seekTo(targetMs)
    },
    onPausePlayback = {
      viewModel.timelineEngine.pause()
      viewModel.playbackEngine.pause()
    },
    onSelectElement = { viewModel.timelineEngine.selectElement(it) },
    onToggleClipSelection = { viewModel.timelineEngine.toggleClipSelection(it) },
    onZoomChange = onZoomChange,
    onMoveClip = { id, delta -> viewModel.timelineEngine.moveClipByDelta(id, delta) },
    onMoveTrack = { trackType, trackIndex, delta -> viewModel.timelineEngine.moveTrackByDelta(trackType, trackIndex, delta) },
    // Continuous-action transactions: one undo step per drag gesture
    // instead of one full timeline snapshot per pointer-move delta.
    onMoveClipStart = { id -> viewModel.beginMoveClip(id) },
    onMoveClipEnd = { id -> viewModel.endMoveClip() },
    onTrimClipLeft = { id, delta -> viewModel.timelineEngine.trimClipLeftByDelta(id, delta) },
    onTrimClipRight = { id, delta -> viewModel.timelineEngine.trimClipRightByDelta(id, delta) },
    onTrimClipLeftStart = { id -> viewModel.beginTrimClipLeft(id) },
    onTrimClipLeftEnd = { id -> viewModel.endTrimClipLeft() },
    onTrimClipRightStart = { id -> viewModel.beginTrimClipRight(id) },
    onTrimClipRightEnd = { id -> viewModel.endTrimClipRight() },
    onToggleTrackLock = { viewModel.timelineEngine.toggleTrackLock(it) },
    onToggleTrackHide = { viewModel.timelineEngine.toggleTrackHide(it) },
    onToggleTrackMute = { viewModel.timelineEngine.toggleTrackMute(it) },
    onToggleTrackSolo = { viewModel.timelineEngine.toggleTrackSolo(it) },
    onCycleTrackHeight = { viewModel.timelineEngine.cycleTrackHeight(it) },
    onReorderVideoClips = { from, to -> viewModel.timelineEngine.reorderVideoClips(from, to) },
    isPlaying = isPlaying,
    onTogglePlayPause = { viewModel.timelineEngine.togglePlayPause() },
    onSplitClip = { viewModel.timelineEngine.splitAtPlayhead() },
    onTrimLeftToPlayhead = { viewModel.timelineEngine.trimClipLeftToPlayhead() },
    onTrimRightToPlayhead = { viewModel.timelineEngine.trimClipRightToPlayhead() },
    onDeleteClip = { viewModel.timelineEngine.deleteSelected() },
    onDuplicateClip = { viewModel.timelineEngine.duplicateSelected() },
    onCopyClip = { viewModel.timelineEngine.copySelectedClips() },
    onPasteClip = { viewModel.timelineEngine.pasteClipsAtPlayhead() },
    onToggleMultiSelect = { viewModel.timelineEngine.toggleMultiSelectMode() },
    onNextPeak = { viewModel.timelineEngine.jumpToNextAudioPeak() },
    onPrevPeak = { viewModel.timelineEngine.jumpToPrevAudioPeak() },
    onNextSilence = { viewModel.timelineEngine.jumpToNextAudioSilence() },
    onPrevSilence = { viewModel.timelineEngine.jumpToPrevAudioSilence() },
    onRemoveSilence = {
      val clipId = viewModel.timelineEngine.selectedClipIds.value.firstOrNull()
      if (clipId != null) viewModel.timelineEngine.removeSilenceFromAudioClip(clipId)
    },
    onToggleWaveformStyle = { viewModel.cycleWaveformStyle() },
    fps = fps,
    isFrameSnapping = isFrameSnapping,
    onStepFrames = { viewModel.timelineEngine.stepFrames(it) },
    onSeekToPrevCut = { viewModel.timelineEngine.seekToPreviousCut() },
    onSeekToNextCut = { viewModel.timelineEngine.seekToNextCut() },
    onToggleFrameSnapping = { viewModel.timelineEngine.toggleFrameSnapping() },
    selectedKeyframeIds = selectedKeyframeIds,
    onSelectKeyframe = { viewModel.timelineEngine.selectKeyframe(it) },
    onMoveKeyframe = { id, time -> viewModel.timelineEngine.moveKeyframe(id, time) },
    onAddAudioKeyframe = { id, time, vol -> viewModel.timelineEngine.addAudioVolumeKeyframe(id, time, vol) },
    onUpdateAudioKeyframe = { id, kfId, time, vol -> viewModel.timelineEngine.updateAudioVolumeKeyframe(id, kfId, time, vol) },
    onDeleteAudioKeyframe = { id, kfId -> viewModel.timelineEngine.deleteAudioVolumeKeyframe(id, kfId) },
    onAddMedia = onAddMedia,
    onAddOverlay = onAddOverlay,
    onToggleMuteAllVideo = { viewModel.timelineEngine.toggleTrackMute(TrackType.MAIN_VIDEO) },
    isTracksSyncEnabled = isTracksSyncEnabled,
    onToggleTracksSync = { viewModel.timelineEngine.toggleTracksSync() },
    onMoveToPlayhead = { viewModel.timelineEngine.moveSelectedClipToPlayhead() },
    onSplitAllTracks = { viewModel.timelineEngine.splitAllTracksAtPlayhead() },
    onScrubStart = { viewModel.onScrubStart() },
    onScrubProgress = { viewModel.onScrubProgress(it) },
    onScrubStop = { viewModel.onScrubStop() },
    modifier = modifier
  )
}

@Composable
private fun EditorTopBar(
  activeResolution: Resolution,
  exportState: ExportState,
  canUndo: Boolean = false,
  canRedo: Boolean = false,
  isLayersOpen: Boolean = false,
  onUndoClick: () -> Unit = {},
  onRedoClick: () -> Unit = {},
  onToggleLayers: () -> Unit = {},
  onBackClick: () -> Unit,
  onExportClick: () -> Unit
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .statusBarsPadding()
      .height(40.dp)
      .background(Color.Black)
      .padding(horizontal = 10.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    // Left: Close (X) + Undo + Redo + Diagnostics Speed HUD
    IconButton(
      onClick = onBackClick,
      modifier = Modifier
        .size(34.dp)
        .testTag("close_btn")
    ) {
      Icon(
        imageVector = Icons.Default.Close,
        contentDescription = "Close",
        tint = Color.White,
        modifier = Modifier.size(20.dp)
      )
    }

    Spacer(modifier = Modifier.width(2.dp))

    IconButton(
      onClick = onUndoClick,
      enabled = canUndo,
      modifier = Modifier
        .size(34.dp)
        .testTag("top_undo_btn")
    ) {
      Icon(
        imageVector = Icons.AutoMirrored.Filled.Undo,
        contentDescription = "Undo",
        tint = if (canUndo) Color.White else Color.White.copy(alpha = 0.35f),
        modifier = Modifier.size(18.dp)
      )
    }

    IconButton(
      onClick = onRedoClick,
      enabled = canRedo,
      modifier = Modifier
        .size(34.dp)
        .testTag("top_redo_btn")
    ) {
      Icon(
        imageVector = Icons.AutoMirrored.Filled.Redo,
        contentDescription = "Redo",
        tint = if (canRedo) Color.White else Color.White.copy(alpha = 0.35f),
        modifier = Modifier.size(18.dp)
      )
    }

    // Layers: opens the floating layer panel under this header. Sits between Redo and the
    // flexible spacer, so it stays in the leading group on every width and never pushes the
    // Export button off-screen.
    IconButton(
      onClick = onToggleLayers,
      modifier = Modifier
        .size(34.dp)
        .testTag("top_layers_btn")
    ) {
      Icon(
        imageVector = Icons.Default.Layers,
        contentDescription = if (isLayersOpen) "Close layers" else "Layers",
        tint = if (isLayersOpen) CyanAccent else Color.White,
        modifier = Modifier.size(18.dp)
      )
    }

    Spacer(modifier = Modifier.weight(1f))

    // Right: compact Export control, matching the Close/Undo/Redo footprint.
    // Keep the action discoverable while avoiding a wide pill that consumes editor chrome.
    val isRendering = exportState is ExportState.Rendering
    Surface(
      // Always clickable: while a render runs the button RESTORES the minimized floating
      // progress overlay (the caller branches on exportState) instead of being disabled.
      onClick = onExportClick,
      shape = CircleShape,
      color = if (!isRendering) Color(0xFF006FE6) else Color(0xFF263244),
      modifier = Modifier
        .size(34.dp)
        .clip(CircleShape)
        .testTag("export_btn")
    ) {
      Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
      ) {
        if (isRendering) {
          val progress = (exportState as ExportState.Rendering).progressPercent
          CircularProgressIndicator(
            progress = { progress },
            modifier = Modifier.size(18.dp),
            strokeWidth = 2.dp,
            color = Color.White
          )
        } else {
          Icon(
            imageVector = Icons.Default.FileUpload,
            contentDescription = "Export",
            tint = Color.White,
            modifier = Modifier.size(18.dp)
          )
        }
      }
    }
  }
}

/**
 * Compact confirmation overlay drawn over the preview while a Filters / Adjust /
 * Video Quality value is being published.
 *
 * It exists because a slider value alone never proved the look reached the picture: this
 * pill is rendered straight from the published [LivePreviewLook], so the user always sees
 * which look and which strengths are live, and on which clip.
 */
@Composable
private fun LiveLookHud(
  entries: List<com.example.ui.components.filter.AppliedLookEntry>,
  caption: String = "Live look",
  modifier: Modifier = Modifier
) {
  val shown = entries.take(4)
  Surface(
    shape = RoundedCornerShape(10.dp),
    color = Color(0xD906151B),
    border = BorderStroke(1.dp, Color(0xFF00D1B2).copy(alpha = 0.65f)),
    contentColor = Color.White,
    modifier = modifier
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      Icon(
        Icons.Default.AutoFixHigh,
        contentDescription = null,
        tint = Color(0xFF00D1B2),
        modifier = Modifier.size(13.dp)
      )
      Column {
        Text(
          text = caption,
          color = Color(0xFF00D1B2),
          fontSize = 8.5.sp,
          fontWeight = FontWeight.Bold,
          letterSpacing = 0.6.sp
        )
        Text(
          text = shown.joinToString("  ·  ") { "${it.label} ${it.value}" } +
            if (entries.size > shown.size) "  ·  +${entries.size - shown.size}" else "",
          color = Color.White,
          fontSize = 10.sp,
          fontWeight = FontWeight.SemiBold,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis
        )
      }
    }
  }
}

/**
 * Advanced Animation direct-manipulation overlay mounted on the video preview. Mounted only
 * while the Normal/Advanced Animation panel is open. Confirm converts the drawn stroke into
 * REAL engine keyframes on the selected clip through the shared MotionPathDrawing maths.
 */
@Composable
private fun EditorAnimationPreviewOverlay(
  viewModel: StudioViewModel,
  playheadState: State<Long>,
  activeTab: EditorToolbarTab?
) {
  if (activeTab != EditorToolbarTab.ANIMATIONS && activeTab != EditorToolbarTab.ADVANCED_ANIMATION &&
    activeTab != EditorToolbarTab.KEYFRAMES) return
  // XC-02/TL-10: the playhead read happens AFTER the visibility guard, so the per-frame
  // subscription exists only while an animation tool tab is open.
  val currentPosMs = playheadState.value
  val toastContext = androidx.compose.ui.platform.LocalContext.current
  com.example.ui.components.animation.AnimationPreviewOverlay(
    viewModel = viewModel,
    currentPosMs = currentPosMs,
    onConfirmStroke = {
      val bridge = com.example.ui.components.animation.AnimationPanelBridge
      fun toast(msg: String) {
        android.widget.Toast.makeText(toastContext, msg, android.widget.Toast.LENGTH_SHORT).show()
      }
      // Resolve the animatable target FIRST: a real engine selection, else the panel's resolved
      // target (fallback). The stroke is NOT consumed until we know where the path should go,
      // so a missing target can be fixed by selecting an item and pressing confirm again.
      val selection = viewModel.timelineEngine.getSelectedClipKeyframes()
      val fallbackId = bridge.targetClipId.value
      val targetId = selection?.first ?: fallbackId
      if (targetId == null) {
        toast("Select an overlay, text, sticker or video to animate first")
        return@AnimationPreviewOverlay
      }
      val stroke = bridge.confirmPathStroke()
      if (stroke.size < 2) {
        toast("Path too short - draw a longer stroke")
        return@AnimationPreviewOverlay
      }
      // Keep the engine selection in agreement with the panel target (covers the fallback case).
      if (selection == null) {
        viewModel.timelineEngine.selectElement(viewModel.timelineEngine.findTrackElementForClip(targetId))
      }
      val clipDur = bridge.activeClipDurationMs(viewModel, targetId)
      bridge.activeClipDuration.value = clipDur
      val smoothness = bridge.pathSmoothness.value
      val maxNodes = com.example.engine.MotionPathDrawing.MAX_PATH_NODES
      // Smoothness 0..1: higher = fewer nodes = smoother curve through the stroke.
      val nodes = (maxNodes * (1f - smoothness * 0.6f)).toInt().coerceIn(6, maxNodes)
      val span = bridge.effectivePathSpanMs().coerceAtMost(clipDur)
      val kfs = com.example.engine.MotionPathDrawing.strokeToKeyframes(stroke, span, nodes)
      if (kfs.isEmpty()) {
        toast("Path too short to animate - draw a longer stroke")
        return@AnimationPreviewOverlay
      }
      // A manual path is explicit user intent for manual movement: a motion-tracking bind would
      // otherwise keep driving the pose and the drawn path would never play.
      val wasTracked = viewModel.timelineEngine.isClipTracked(targetId)
      if (wasTracked) viewModel.timelineEngine.detachClipTracking(targetId)
      viewModel.timelineEngine.updateClipKeyframes(targetId, kfs)
      bridge.hasMotionPath.value = true
      val targetLabel = bridge.targetName.value ?: "item"
      toast(
        if (wasTracked) "Path applied to $targetLabel (tracking detached)"
        else "Path applied to $targetLabel"
      )
    },
    modifier = Modifier.fillMaxSize()
  )
}

@Composable
fun VideoPreviewSurface(
  timeline: Timeline,
  playheadState: State<Long>,
  isPlaying: Boolean = false,
  aspectRatio: AspectRatio,
  selectedElement: SelectedTrackElement = SelectedTrackElement.None,
  onSelectElement: (SelectedTrackElement) -> Unit = {},
  onUpdateOverlay: (VideoClip) -> Unit = {},
  /** Publishes a preview-only crop draft while the Crop tool frames an overlay (PIP) clip. */
  onCropOverlayChanged: (String, CropSettings) -> Unit = { _, _ -> },
  onUpdateText: (TextClip) -> Unit = {},
  onUpdateSticker: (StickerClip) -> Unit = {},
  onTransformStart: () -> Unit = {},
  onTransformEnd: () -> Unit = {},
  onDeleteClip: (String) -> Unit = {},
  onDuplicateClip: (String) -> Unit = {},
  onEditText: ((TextClip) -> Unit)? = null,
  player: ExoPlayer? = null,
  onGetOverlayPlayer: ((String) -> ExoPlayer?)? = null,
  /** Overlay clips whose ExoPlayer exists (observable so the video layer appears with the player). */
  overlayPlayerIds: Set<String> = emptySet(),
  onBindOverlaySurface: ((String, android.view.TextureView) -> Unit)? = null,
  liveLook: LivePreviewLook? = null,
  /** Non-null ONLY on the main editor surface: enables the relight handle overlay. */
  editorViewModel: StudioViewModel? = null,
  /** Retouch panel open -> the positional relight handles are interactive on the preview. */
  relightHandlesVisible: Boolean = false,
  /**
   * The underlying playback engine, always non-null. Used to pre-mount the compositor's
   * TextureView so its SurfaceTexture is registered in the engine's `compositorSurfaces`
   * BEFORE the user taps their first effect. Without this pre-mount, the first effect tap
   * activates the compositor into a surface-less window and requestRender is a silent no-op.
   * When the compositor is not active the TextureView stays transparent so the player path
   * underneath is what the user sees.
   */
  playbackEngine: com.example.engine.playback.VideoPlaybackEngine,
  /** The inline preview owns the player surface; a fullscreen dialog surface is secondary. */
  isPrimarySurface: Boolean = true,
  /** True while the Effects tap-preview waits for the compositor's first processed frame. */
  showEffectPreviewLoading: Boolean = false,
  onToggleFullscreen: (() -> Unit)? = null,
  onAddMedia: (() -> Unit)? = null,
  /** Advanced Animation direct-manipulation overlay (keyframe drag / path draw on preview). */
  animationOverlayContent: (@Composable () -> Unit)? = null,
  modifier: Modifier = Modifier
) {
  com.example.engine.ai.TrackingEvalContext.bind(timeline)
  // XC-02/TL-10: the playhead is read HERE — the preview's own scope — instead of in
  // EditorScreen's root, so per-frame clock ticks recompose only this preview content,
  // never the whole editor screen. Values and timing are identical to the old root read.
  val currentPosMs = playheadState.value
  // The player fallback and its edit targets must use the same time, visibility and painter
  // order as the GL preview/export. Selection is not a reason to paint an inactive clip.
  val evaluator = remember { com.example.engine.timeline.TimelineEvaluator() }
  val frame = remember(timeline, currentPosMs) { evaluator.evaluate(timeline, currentPosMs).toComposedFrame() }
  val compositorActive by playbackEngine.compositorActive.collectAsState()
  val activeClip = frame.activeClip
  val cropDraftVersion by com.example.engine.crop.CropDraftRegistry.version.collectAsState()
  // Crop tool framing a clip on the preview: that clip's crop is suppressed (draft AND committed)
  // so the preview shows the FULL source and the crop window is drawn on top of it.
  val cropSessionId by com.example.engine.crop.CropEditSession.suppressedClipId.collectAsState()
  val activeCrop = remember(activeClip?.id, activeClip?.crop, cropDraftVersion, cropSessionId) {
    com.example.engine.crop.resolvedCropForPresentation(activeClip, includeDrafts = true)
  }
  val activeEffects = frame.activeEffects.map { it.clip.copy(intensity = it.intensity) }

  // Calculate accumulated motion transform from active effects (shake, zoom, skater zoom, vertigo dolly, spin, pan, mirror)
  val effectMotion = remember(activeEffects, currentPosMs) {
    if (activeEffects.isEmpty()) {
      VideoEffectRenderer.EffectMotionTransform()
    } else {
      VideoEffectRenderer.calculateMotionTransform(activeEffects, currentPosMs)
    }
  }

  val transitionPose = frame.activeTransition?.let { transition ->
    com.example.engine.composition.TransitionPreviewMotion.resolve(
      transition.type, transition.progress, incoming = activeClip?.id == transition.clipAfter.id
    )
  }
  val clipTransform = frame.activeClipTransform

  val liveApplies = PreviewLookPolicy.appliesTo(liveLook, activeClip?.id)
  val previewAdjustments = if (liveApplies && liveLook != null) {
    liveLook.adjustments
  } else {
    activeClip?.adjustments ?: timeline.adjustments
  }
  val previewFilter = if (liveApplies && liveLook != null) {
    liveLook.filter
  } else {
    activeClip?.filter ?: timeline.filter
  }

  // Color Matrix for video adjustments, filter presets, and active color effects matching export pipeline
  val androidCombinedMatrix = remember(previewAdjustments, previewFilter, timeline.filter, activeEffects, currentPosMs) {
    val baseMatrix = com.example.engine.composition.ColorFilterGenerator.createCombinedMatrix(
      previewAdjustments,
      timeline.filter,
      previewFilter
    )
    val resultMatrix = android.graphics.ColorMatrix(baseMatrix)
    if (activeEffects.isNotEmpty()) {
      val effectMat = VideoEffectRenderer.calculateEffectColorMatrix(activeEffects, currentPosMs)
      if (effectMat != null) {
        resultMatrix.postConcat(effectMat)
      }
    }
    resultMatrix
  }

  // Live look HUD: the Filters / Adjust / Video Quality sheet publishes a look; this confirms
  // it on the picture itself, so "where is the colour/filter set" is answered without hunting
  // through the sliders. Auto-hides shortly after the last change.
  val hudEntries = remember(liveLook) {
    liveLook?.let { look ->
      com.example.ui.components.filter.appliedLookEntries(
        adjustments = look.adjustments,
        filter = look.filter,
        lutName = null,
        onAdjustmentsChange = {},
        onFilterChange = {},
        onClearLut = {}
      )
    } ?: emptyList()
  }
  // When the published look belongs to a clip that is not on screen the picture legitimately
  // does not change. Name that clip instead of leaving an apparently frozen preview.
  val hudTargetName: String? = remember(liveLook, timeline) {
    val id = liveLook?.clipId ?: return@remember null
    (timeline.videoClips.firstOrNull { it.id == id } ?: timeline.overlayClips.firstOrNull { it.id == id })?.name
  }
  val hudCaption = when {
    liveLook == null || liveApplies -> "Live look"
    !hudTargetName.isNullOrBlank() -> "On ${hudTargetName.take(16)}"
    else -> "Live look"
  }
  var hudVisible by remember { mutableStateOf(false) }
  LaunchedEffect(liveLook) {
    if (liveLook == null || hudEntries.isEmpty()) {
      hudVisible = false
      return@LaunchedEffect
    }
    hudVisible = true
    delay(1800L)
    hudVisible = false
  }

  val isIdentityFilter = remember(androidCombinedMatrix) {
    com.example.engine.composition.ColorFilterGenerator.isIdentityMatrix(androidCombinedMatrix)
  }

  val combinedColorFilter = remember(androidCombinedMatrix, isIdentityFilter) {
    if (isIdentityFilter) null else ColorFilter.colorMatrix(ColorMatrix(androidCombinedMatrix.array))
  }

  // Pinch-to-zoom & pan inspection state
  var previewZoomScale by remember { mutableFloatStateOf(1.0f) }
  var previewPanOffset by remember { mutableStateOf(Offset.Zero) }
  var showSafeAreas by remember { mutableStateOf(false) }
  var showGrid by remember { mutableStateOf(false) }
  var showCenterGuides by remember { mutableStateOf(false) }

  Card(
    modifier = modifier
      // Contain-size the project canvas in whatever area the editor gives it (see
      // previewCanvasSize): the canvas is the whole frame, never a centre-cropped part of it.
      // `Modifier.aspectRatio(..., matchHeightConstraintsFirst = true)` was used here and sized a
      // 16:9 canvas to the full available HEIGHT, i.e. ~2x the available width - the overflow was
      // clipped, so the first clip appeared zoomed out / smaller than its correct display size.
      .previewCanvasSize(aspectRatio.ratio)
      .clip(RoundedCornerShape(12.dp))
      .border(1.dp, StudioBorder, RoundedCornerShape(12.dp)),
    colors = CardDefaults.cardColors(containerColor = Color(timeline.canvasBackgroundColor))
  ) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .clip(RoundedCornerShape(12.dp))
        .pointerInput(Unit) {
          detectTapGestures(
            onDoubleTap = {
              if (previewZoomScale > 1.05f) {
                previewZoomScale = 1.0f
                previewPanOffset = Offset.Zero
              } else {
                previewZoomScale = 2.0f
              }
            }
          )
        }
        .pointerInput(selectedElement) {
          detectTransformGestures { _, pan, zoom, _ ->
            // Only allow preview frame zooming/panning when no overlay element is selected
            if (selectedElement == SelectedTrackElement.None && (zoom != 1.0f || previewZoomScale > 1.05f)) {
              val oldScale = previewZoomScale
              val newScale = (oldScale * zoom).coerceIn(1.0f, 5.0f)
              previewZoomScale = newScale
              if (newScale > 1.0f) {
                val maxX = (newScale - 1f) * 400f
                val maxY = (newScale - 1f) * 400f
                val newPanX = (previewPanOffset.x + pan.x).coerceIn(-maxX, maxX)
                val newPanY = (previewPanOffset.y + pan.y).coerceIn(-maxY, maxY)
                previewPanOffset = Offset(newPanX, newPanY)
              } else {
                previewPanOffset = Offset.Zero
              }
            }
          }
        }
    ) {
      // Zoomable and Pannable Frame Content Container
      Box(
        modifier = Modifier
          .fillMaxSize()
          .graphicsLayer {
            scaleX = previewZoomScale
            scaleY = previewZoomScale
            translationX = previewPanOffset.x
            translationY = previewPanOffset.y
          }
      ) {
        InteractiveTransformOverlay(
          frame = frame,
          allowOffscreenTextHandles = !isPlaying,
          selectedElement = selectedElement,
          onSelectElement = onSelectElement,
          onUpdateText = onUpdateText,
          onUpdateOverlay = onUpdateOverlay,
          onCropOverlayChanged = onCropOverlayChanged,
          onUpdateSticker = onUpdateSticker,
          onDeleteClip = onDeleteClip,
          onDuplicateClip = onDuplicateClip,
          onEditText = onEditText,
          getOverlayPlayer = onGetOverlayPlayer,
          overlayPlayerIds = overlayPlayerIds,
          drawLayerPixels = !compositorActive,
          onBindOverlaySurface = onBindOverlaySurface,
          timeline = timeline,
          liveLook = liveLook,
          modifier = Modifier.fillMaxSize()
        ) {
          // Background Video / Image Layer. The player layer STAYS COMPOSED while the GPU
          // compositor draws: the compositor's TextureView is transparent until its first graded
          // frame lands, so the frozen player frame below fills that gap - activating the GPU
          // preview no longer flashes black (CapCut-style swap). The video track is disabled in
          // compositor mode, so the player below simply holds its last presented frame.
          if (activeClip != null) {
            Box(
              modifier = Modifier
                .zIndex(if (compositorActive) -1f else frame.visualZ(activeClip.id).toFloat())
                .fillMaxSize()
                .graphicsLayer {
                  val baseScaleX = clipTransform?.scaleX ?: 1f
                  val baseScaleY = clipTransform?.scaleY ?: 1f
                  val baseRot = clipTransform?.rotation ?: 0f
                  val baseTransX = (clipTransform?.posX ?: 0f) * size.width
                  val baseTransY = (clipTransform?.posY ?: 0f) * size.height
                  val baseAlpha = clipTransform?.opacity ?: 1f
                  val pose = transitionPose

                  // Real 3D state (Advanced Animation 3D presets / 3D Normal presets): the plain
                  // preview approximates the GL pipeline's perspective divide with the Compose
                  // camera - same model (Perspective3D docs), so the motion direction matches
                  // export. Depth translates along Z; the w-divide becomes a scale factor.
                  var depthScale = 1f
                  val kf3d = clipTransform
                  if (kf3d != null && kf3d.has3D) {
                    rotationX = kf3d.rotationX
                    rotationY = kf3d.rotationY
                    // Compose cameraDistance is in dp-like units (multiplied by density): a GL
                    // camera at `perspective` NDC units from a frame `size.height` px tall sits at
                    // perspective * size.height / 2 px.
                    cameraDistance = (kf3d.perspective.coerceAtLeast(0.5f) * size.height * 0.5f) / density
                    if (kf3d.depthZ != 0f) {
                      depthScale = kf3d.perspective /
                        (kf3d.perspective - kf3d.depthZ).coerceAtLeast(0.1f)
                    }
                  }

                  // Flip Tool / Rotate ops commit flipHorizontal / flipVertical / rotationDegrees
                  // on the clip itself (NOT on keyframes). The GPU compositor reads those same
                  // three fields when it is active, but when no effect switches the compositor on
                  // the preview is drawn by the player path / AsyncImage / SyntheticClipPreview
                  // below this graphicsLayer — and they did not honour the clip's transform, so a
                  // flip or rotate on an image (or a plain video with no effects) did nothing
                  // visibly. Composing them into this layer (negative scale for flips, additive
                  // degrees for rotation) makes the non-compositor preview match the compositor's
                  // matrix (translate -> rotate -> scale, scale carries the flip sign) exactly, so
                  // flip/rotate changes are visible the very next frame in BOTH render paths.
                  val flipScaleX = if (activeClip?.flipHorizontal == true) -1f else 1f
                  val flipScaleY = if (activeClip?.flipVertical == true) -1f else 1f
                  val clipRotationDegrees = activeClip?.rotationDegrees?.toFloat() ?: 0f
                  val baseRotation = baseRot + effectMotion.rotation + (pose?.rotationDeg ?: 0f) + clipRotationDegrees
                  val transformScaleX = baseScaleX * depthScale * effectMotion.scaleX * (pose?.scale ?: 1f)
                  val transformScaleY = baseScaleY * depthScale * effectMotion.scaleY * (pose?.scale ?: 1f)
                  val crop = activeCrop
                  val cropTransform = if (crop != null && activeClip != null && size.width > 0f && size.height > 0f) {
                    val clip = activeClip
                    val textureRotation = if (clip.isVideo) {
                      if (clip.naturalRotation != 0) clip.naturalRotation else clip.rotationDegrees
                    } else 0
                    val (sourceW, sourceH) = AspectRatio.resolveEffectiveDimensions(
                      clip.width, clip.height, textureRotation
                    )
                    val sourceAspect = sourceW.toFloat() / sourceH.coerceAtLeast(1)
                    val fittedW = minOf(size.width, size.height * sourceAspect)
                    val fittedH = minOf(size.height, size.width / sourceAspect.coerceAtLeast(1e-3f))
                    val baseHalf = com.example.engine.crop.CropRenderTransformResolver.rotatedPhysicalHalfExtents(
                      fittedW * 0.5f, fittedH * 0.5f, baseRotation
                    )
                    val currentHalf = com.example.engine.crop.CropRenderTransformResolver.rotatedPhysicalHalfExtents(
                      fittedW * kotlin.math.abs(transformScaleX) * 0.5f,
                      fittedH * kotlin.math.abs(transformScaleY) * 0.5f,
                      baseRotation
                    )
                    com.example.engine.crop.CropRenderTransformResolver.resolve(
                      crop = crop,
                      baseHalfWidthPx = baseHalf.first,
                      baseHalfHeightPx = baseHalf.second,
                      currentHalfWidthPx = currentHalf.first,
                      currentHalfHeightPx = currentHalf.second,
                      targetHalfWidthPx = size.width * 0.5f,
                      targetHalfHeightPx = size.height * 0.5f
                    )
                  } else null
                  val cropZoom = cropTransform?.zoom ?: 1f
                  val cropFlipX = if (cropTransform?.flipHorizontal == true) -1f else 1f
                  val cropFlipY = if (cropTransform?.flipVertical == true) -1f else 1f

                  scaleX = transformScaleX * flipScaleX * cropZoom * cropFlipX
                  scaleY = transformScaleY * flipScaleY * cropZoom * cropFlipY
                  rotationZ = baseRotation + (cropTransform?.rotationDegrees ?: 0f)
                  translationX = baseTransX + effectMotion.translationX * size.width + (pose?.translateX ?: 0f) * size.width + (cropTransform?.translationX ?: 0f)
                  translationY = baseTransY + effectMotion.translationY * size.height + (pose?.translateY ?: 0f) * size.height + (cropTransform?.translationY ?: 0f)
                  alpha = (baseAlpha * effectMotion.alpha * (pose?.opacity ?: 1f)).coerceIn(0f, 1f)
                }
                .drawWithContent {
                  val pose = transitionPose
                  if (pose?.clipStart != null && pose.clipEnd != null) {
                    clipRect(
                      left = pose.clipStart * size.width,
                      top = 0f,
                      right = pose.clipEnd * size.width,
                      bottom = size.height
                    ) {
                      this@drawWithContent.drawContent()
                    }
                  } else {
                    drawContent()
                  }
                },
              contentAlignment = Alignment.Center
            ) {
              // Always attach the TextureView for a video clip that has a player. Gating on a
              // remembered isRealPlayableMedia() check left reopened projects without a surface
              // (black picture, no audio) even after the clip URI was hydrated to a local file.
              if (activeClip.isVideo && player != null) {
                val clipRot = if (activeClip.naturalRotation != 0) activeClip.naturalRotation else activeClip.rotationDegrees
                val (clipW, clipH) = AspectRatio.resolveEffectiveDimensions(activeClip.width, activeClip.height, clipRot)
                val videoFilterMatrix = remember(previewAdjustments, previewFilter) {
                  PreviewDisplayFilter.matrixFor(previewAdjustments, previewFilter)
                }
                key(player) {
                AndroidView(
                  factory = { ctx ->
                    android.view.TextureView(ctx).apply {
                      layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                      )
                      surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                          PreviewVideoSurfaceRegistry.attach(player, this@apply, isPrimarySurface)
                        }
                        override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                          applyTextureViewAspectFit(this@apply, clipW, clipH)
                        }
                        override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
                          PreviewVideoSurfaceRegistry.detach(player, this@apply)
                          return true
                        }
                        override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {}
                      }
                      if (isAvailable) PreviewVideoSurfaceRegistry.attach(player, this, isPrimarySurface)
                      addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        applyTextureViewAspectFit(this, clipW, clipH)
                      }
                      applyTextureViewAspectFit(this, clipW, clipH)
                      PreviewDisplayFilter.apply(this, videoFilterMatrix)
                    }
                  },
                  update = { tv ->
                    // Always route through the registry: it knows whether this view still owns the
                    // player output (closing the fullscreen dialog used to leave the inline preview
                    // without any surface, frozen on its last frame).
                    PreviewVideoSurfaceRegistry.attach(player, tv, isPrimarySurface)
                    applyTextureViewAspectFit(tv, clipW, clipH)
                    PreviewDisplayFilter.apply(tv, videoFilterMatrix)
                  },
                  onReset = { /* Preserve texture view across recompositions */ },
                  onRelease = { tv ->
                    PreviewVideoSurfaceRegistry.detach(player, tv)
                  },
                  modifier = Modifier.fillMaxSize()
                )
                }
              } else if (!activeClip.isVideo && activeClip.uri.isNotBlank() && !activeClip.uri.startsWith("stock://") && !activeClip.uri.startsWith("sample://")) {
                AsyncImage(
                  model = activeClip.uri,
                  contentDescription = activeClip.name,
                  contentScale = ContentScale.Fit,
                  colorFilter = combinedColorFilter,
                  modifier = Modifier.fillMaxSize()
                )
              } else {
                SyntheticClipPreview(
                  clip = activeClip,
                  currentPosMs = currentPosMs,
                  colorFilter = combinedColorFilter,
                  modifier = Modifier.fillMaxSize()
                )
              }
              val flash = transitionPose?.flash ?: 0f
              if (flash > 0.01f) {
                Box(
                  modifier = Modifier
                    .fillMaxSize()
                    .background(Color.White.copy(alpha = (flash * 0.85f).coerceIn(0f, 1f)))
                )
              }
            }
          } else if (!timeline.hasAnyTrackContent) {
            Box(
              modifier = Modifier
                .fillMaxSize()
                .clickable { onAddMedia?.invoke() }
                .testTag("empty_timeline_canvas"),
              contentAlignment = Alignment.Center
            ) {
              Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
              ) {
                Box(
                  modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1E293B))
                    .border(1.dp, CyanAccent.copy(alpha = 0.5f), CircleShape),
                  contentAlignment = Alignment.Center
                ) {
                  Icon(
                    imageVector = Icons.Default.VideoLibrary,
                    contentDescription = "Add Media",
                    tint = CyanAccent,
                    modifier = Modifier.size(26.dp)
                  )
                }
                Text(
                  text = "Tap to add video or photo",
                  style = MaterialTheme.typography.bodyMedium.copy(
                    color = TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                  )
                )
                Text(
                  text = "Clean blank timeline ready for your media",
                  style = MaterialTheme.typography.labelSmall.copy(
                    color = TextTertiary,
                    fontSize = 11.sp
                  )
                )
              }
            }
          }

          // GPU compositor output, drawn ON TOP of the (frozen) player layer above: its
          // TextureView is transparent until the first graded frame is presented, so the swap
          // from the player path is flash-free. All visual pixels are composited here; edit handles draw above.
          //
          // Real-device fix: ALWAYS mount the compositor's TextureView (even when the compositor
          // is not yet active) so its SurfaceTexture is attached to the engine BEFORE the user
          // taps their first effect. The first effect tap activates the compositor; on a fresh
          // activation the engine's `enterCompositorMode` reads `compositorSurfaces.lastOrNull`
          // and immediately binds the already-attached surface. Without this pre-mount, the
          // compositor activated into a surface-less window, `requestRender` was a silent no-op,
          // and the user saw no effect at all - the surface attached a frame or two later, by
          // which time the user had already concluded "the effect did nothing".
          //
          // Delete-effect fix: the view is INVISIBLE (alpha 0) whenever the compositor is not
          // active. The old code left the last composited frame painted on this always-mounted
          // TextureView after the compositor tore down - it covered the live player path, so the
          // preview froze on the deleted effect's final frame while the play button kept working:
          // the "deleted the effect and now nothing plays / a small image stays" report. Keeping
          // the view mounted (not removed) preserves the pre-mount fix above.
          com.example.ui.components.player.PreviewCompositorView(
            playbackEngine,
            Modifier
              .fillMaxSize()
              .zIndex(if (compositorActive) 0f else -2f)
              .graphicsLayer { alpha = if (compositorActive) 1f else 0f }
          )
        }

        // Crop tool: the crop window is edited ON the video preview. While the tool is open the
        // preview renders the FULL source (CropEditSession) and this overlay draws the frame and
        // owns the drag / edge / pinch gestures, publishing preview-only crop drafts. It sits above
        // the compositor surface so the frame is visible in both render paths.
        // The null checks sit directly on editorViewModel / activeClip so both smart-cast inside
        // the block (a check on a derived val would not carry the cast to the original).
        val cropViewModel = editorViewModel
        if (cropViewModel != null && activeClip != null && activeClip.id == cropSessionId) {
          val cropClip = activeClip
          val cropTextureRotation = if (cropClip.isVideo) {
            if (cropClip.naturalRotation != 0) cropClip.naturalRotation else cropClip.rotationDegrees
          } else 0
          val (cropSourceW, cropSourceH) = AspectRatio.resolveEffectiveDimensions(
            cropClip.width, cropClip.height, cropTextureRotation
          )
          val cropSettings = com.example.engine.crop.resolvedCropOf(cropClip, includeDrafts = true)
            ?: CropSettings()
          val cropPreset = CropPreset.byId(cropSettings.presetId) ?: CropPreset.CUSTOM
          val cropConfiguration = LocalConfiguration.current
          val cropDeviceAspect = if (cropConfiguration.screenHeightDp > 0) {
            cropConfiguration.screenWidthDp.toFloat() / cropConfiguration.screenHeightDp.toFloat()
          } else CropPreset.FALLBACK_5_8_ASPECT
          val cropKf = clipTransform
          val cropDepthScale = if (cropKf != null && cropKf.has3D && cropKf.depthZ != 0f) {
            cropKf.perspective / (cropKf.perspective - cropKf.depthZ).coerceAtLeast(0.1f)
          } else 1f
          // The media layer's graphicsLayer (and every other preview overlay, e.g. the tracking
          // boxes) already sits on the NATURALLY ROTATED picture: the decoder/TextureView presents
          // the upright frame, so the layer transform carries only the keyframe/effect/transition
          // rotation. Adding naturalRotation here would turn the crop window 90 degrees off the
          // picture it is supposed to frame.
          val cropTrackType = if (timeline.videoClips.any { it.id == cropClip.id }) TrackType.MAIN_VIDEO else TrackType.OVERLAY
          com.example.ui.components.crop.CropPreviewFrameOverlay(
            clipId = cropClip.id,
            crop = cropSettings,
            sourceAspectRatio = cropSourceW.toFloat() / cropSourceH.coerceAtLeast(1),
            transform = com.example.ui.components.crop.CropPreviewLayerTransform(
              scaleX = (cropKf?.scaleX ?: 1f) * cropDepthScale * effectMotion.scaleX * (transitionPose?.scale ?: 1f),
              scaleY = (cropKf?.scaleY ?: 1f) * cropDepthScale * effectMotion.scaleY * (transitionPose?.scale ?: 1f),
              rotationDegrees = (cropKf?.rotation ?: 0f) + effectMotion.rotation +
                (transitionPose?.rotationDeg ?: 0f) + cropClip.rotationDegrees,
              translationXFraction = (cropKf?.posX ?: 0f) + effectMotion.translationX + (transitionPose?.translateX ?: 0f),
              translationYFraction = (cropKf?.posY ?: 0f) + effectMotion.translationY + (transitionPose?.translateY ?: 0f),
              flipHorizontal = cropClip.flipHorizontal,
              flipVertical = cropClip.flipVertical
            ),
            lockedAspect = cropPreset.resolvedAspect(cropDeviceAspect),
            enabled = !cropClip.isLocked &&
              !com.example.engine.timeline.TimelineTrackLocks.isLocked(timeline, cropTrackType, cropClip.trackIndex),
            onCropChanged = { cropViewModel.updateCropDraft(cropClip.id, it) },
            startInsideFrame = true,
            modifier = Modifier.fillMaxSize()
          )
        }

        // Effect tap-preview loading indicator: shown from the tap until the GPU compositor has
        // PROVEN it presented the processed frame (or a short timeout) - never during playback.
        if (showEffectPreviewLoading && !isPlaying) {
          Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
              modifier = Modifier.size(30.dp),
              strokeWidth = 3.dp,
              color = Color(0xFF10B981)
            )
          }
        }

        // Active Visual Effects Overlay (procedural shaders, flares, sparks, scanlines, glitch, wings, grids)
        if (!compositorActive && activeEffects.isNotEmpty()) {
          androidx.compose.foundation.Canvas(
            modifier = Modifier.fillMaxSize()
          ) {
            val w = size.width.toInt()
            val h = size.height.toInt()
            if (w > 0 && h > 0) {
              drawIntoCanvas { composeCanvas ->
                try {
                  VideoEffectRenderer.renderEffectsOnCanvas(
                    canvas = composeCanvas.nativeCanvas,
                    activeEffects = activeEffects,
                    currentPosMs = currentPosMs,
                    width = w,
                    height = h
                  )
                } catch (e: Throwable) {
                  android.util.Log.w("VideoPreviewSurface", "Error rendering active effects on canvas", e)
                }
              }
            }
          }
        }

        // Advanced Animation direct-manipulation layer (keyframe drag + motion path drawing on
        // the LIVE preview). The content is provided by the caller, which owns the viewModel and
        // the active toolbar tab; null = no Animation panel open, nothing is mounted.
        animationOverlayContent?.invoke()

        // Relighting direct-manipulation handles (move / resize / rotate the positional lights
        // on the LIVE preview). The handles read the RESOLVED layout of the last GPU frame, so
        // what the user drags IS the geometry the light shader renders; every gesture commits
        // through the same RETOUCH_EDIT history as the panel sliders.
        if (relightHandlesVisible && editorViewModel != null) {
          com.example.ui.components.retouch.RelightHandlesOverlay(
            viewModel = editorViewModel,
            clipId = editorViewModel.getSelectedRetouchClip()?.id ?: activeClip?.id,
            visible = relightHandlesVisible,
            modifier = Modifier.fillMaxSize(),
          )
        }

        // Safe Areas, Rule-of-Thirds Grid, and Center Crosshair Guidelines (Editor Only)
        if (showSafeAreas || showGrid || showCenterGuides) {
          androidx.compose.foundation.Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height

            // 1. Rule of Thirds Grid (3x3)
            if (showGrid) {
              val lineAlpha = 0.35f
              drawLine(Color.White.copy(alpha = lineAlpha), Offset(w / 3f, 0f), Offset(w / 3f, h), strokeWidth = 1.dp.toPx())
              drawLine(Color.White.copy(alpha = lineAlpha), Offset(2f * w / 3f, 0f), Offset(2f * w / 3f, h), strokeWidth = 1.dp.toPx())
              drawLine(Color.White.copy(alpha = lineAlpha), Offset(0f, h / 3f), Offset(w, h / 3f), strokeWidth = 1.dp.toPx())
              drawLine(Color.White.copy(alpha = lineAlpha), Offset(0f, 2f * h / 3f), Offset(w, 2f * h / 3f), strokeWidth = 1.dp.toPx())
            }

            // 2. Center Crosshair Guides
            if (showCenterGuides) {
              drawLine(CyanAccent.copy(alpha = 0.6f), Offset(w / 2f, 0f), Offset(w / 2f, h), strokeWidth = 1.5.dp.toPx())
              drawLine(CyanAccent.copy(alpha = 0.6f), Offset(0f, h / 2f), Offset(w, h / 2f), strokeWidth = 1.5.dp.toPx())
              drawCircle(CyanAccent, radius = 3.dp.toPx(), center = Offset(w / 2f, h / 2f))
            }

            // 3. Title Safe Area (90% boundary: 5% inset) and Action Safe Area (80% boundary: 10% inset)
            if (showSafeAreas) {
              // Action Safe (80%) - Amber/Gold
              drawRect(
                color = GoldAccent.copy(alpha = 0.5f),
                topLeft = Offset(w * 0.10f, h * 0.10f),
                size = androidx.compose.ui.geometry.Size(w * 0.80f, h * 0.80f),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5.dp.toPx())
              )
              // Title Safe (90%) - Cyan
              drawRect(
                color = CyanAccent.copy(alpha = 0.5f),
                topLeft = Offset(w * 0.05f, h * 0.05f),
                size = androidx.compose.ui.geometry.Size(w * 0.90f, h * 0.90f),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5.dp.toPx())
              )
            }
          }
        }
      }

      // Live look HUD: confirms on the picture itself what the Filters / Adjust /
      // Video Quality sheet just published. It fades out on its own so it never sits in
      // the way, and re-appears on every change while the sheet is open.
      androidx.compose.animation.AnimatedVisibility(
        visible = hudVisible && hudEntries.isNotEmpty(),
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier
          .align(Alignment.BottomStart)
          .padding(start = 8.dp, bottom = 8.dp)
      ) {
        LiveLookHud(
          entries = hudEntries,
          caption = hudCaption,
          modifier = Modifier.testTag("live_look_hud")
        )
      }

      // Floating Zoom Scale Reset Badge (Top-Left overlay when zoomed in)
      if (previewZoomScale > 1.05f) {
        Surface(
          onClick = {
            previewZoomScale = 1.0f
            previewPanOffset = Offset.Zero
          },
          shape = RoundedCornerShape(16.dp),
          color = CyanAccent.copy(alpha = 0.95f),
          contentColor = Color.Black,
          modifier = Modifier
            .align(Alignment.TopStart)
            .padding(8.dp)
            .testTag("reset_zoom_badge")
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
          ) {
            Icon(
              Icons.Default.FitScreen,
              contentDescription = "Reset Zoom",
              modifier = Modifier.size(14.dp)
            )
            Text(
              text = "%.1fx (Reset)".format(previewZoomScale),
              style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp
              )
            )
          }
        }
      }

      // Fullscreen button overlay in video preview corner
      if (onToggleFullscreen != null) {
        IconButton(
          onClick = onToggleFullscreen,
          modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(8.dp)
            .size(32.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.6f))
            .testTag("preview_fullscreen_overlay_btn")
        ) {
          Icon(
            Icons.Default.Fullscreen,
            contentDescription = "Fullscreen",
            tint = Color.White,
            modifier = Modifier.size(18.dp)
          )
        }
      }

      // ---- Export redesign -----------------------------------------------------------------
      // The Export Settings sheet and the floating export progress overlay are mounted at the
      // root of EditorScreen (single instance, whole-screen scope). This surface previously
      // hosted them, but its scope has neither `viewModel` nor the sheet visibility state.
    }
  }
}

@Composable
private fun TimelineControlsBar(
  isPlaying: Boolean,
  currentPosMs: Long,
  totalDurationMs: Long,
  zoom: Float,
  canUndo: Boolean,
  canRedo: Boolean,
  isSnapping: Boolean,
  onTogglePlay: () -> Unit,
  onStop: () -> Unit,
  onStepBack: () -> Unit,
  onStepForward: () -> Unit,
  onUndoClick: () -> Unit,
  onRedoClick: () -> Unit,
  onToggleSnapping: () -> Unit,
  onSplit: () -> Unit,
  onDelete: () -> Unit,
  onAddKeyframe: () -> Unit,
  onAddMedia: () -> Unit,
  onZoomChange: (Float) -> Unit,
  onToggleFullscreen: (() -> Unit)? = null
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .background(StudioSurface)
      .drawBehind {
        drawLine(
          color = StudioBorder,
          start = Offset(0f, size.height),
          end = Offset(size.width, size.height),
          strokeWidth = 1.dp.toPx()
        )
      }
      .padding(horizontal = 8.dp, vertical = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween
  ) {
    // Left: Fullscreen icon & Timecode (e.g., 00:07 / 00:29)
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      if (onToggleFullscreen != null) {
        IconButton(
          onClick = onToggleFullscreen,
          modifier = Modifier
            .size(32.dp)
            .testTag("timeline_fullscreen_button")
        ) {
          Icon(
            Icons.Default.Fullscreen,
            contentDescription = "Fullscreen",
            tint = TextPrimary,
            modifier = Modifier.size(20.dp)
          )
        }
      }

      Text(
        text = "${formatDurationShort(currentPosMs)} / ${formatDurationShort(totalDurationMs)}",
        style = MaterialTheme.typography.labelMedium.copy(
          color = TextPrimary,
          fontWeight = FontWeight.Bold,
          fontSize = 12.sp
        ),
        modifier = Modifier.testTag("timeline_timecode_display")
      )
    }

    // Center: Frame Step Back, Prominent Sky Blue Play/Pause, Frame Step Forward
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
      IconButton(onClick = onStepBack, modifier = Modifier.size(30.dp)) {
        Icon(Icons.Default.SkipPrevious, contentDescription = "-1 Frame", tint = TextSecondary, modifier = Modifier.size(18.dp))
      }

      IconButton(
        onClick = onTogglePlay,
        modifier = Modifier
          .size(38.dp)
          .clip(CircleShape)
          .background(CyanAccent)
          .testTag("timeline_play_pause")
      ) {
        Icon(
          if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
          contentDescription = "Play/Pause",
          tint = Color.White,
          modifier = Modifier.size(22.dp)
        )
      }

      IconButton(onClick = onStepForward, modifier = Modifier.size(30.dp)) {
        Icon(Icons.Default.SkipNext, contentDescription = "+1 Frame", tint = TextSecondary, modifier = Modifier.size(18.dp))
      }
    }

    // Right: Snapping, Undo, Redo, Quick Split, Delete
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
      IconButton(
        onClick = onToggleSnapping,
        modifier = Modifier.size(30.dp).testTag("editor_snapping_button")
      ) {
        Icon(
          Icons.Default.Adjust,
          contentDescription = "Snapping",
          tint = if (isSnapping) CyanAccent else TextTertiary,
          modifier = Modifier.size(17.dp)
        )
      }

      IconButton(
        onClick = onUndoClick,
        enabled = canUndo,
        modifier = Modifier.size(30.dp).testTag("editor_undo_button")
      ) {
        Icon(
          Icons.AutoMirrored.Filled.Undo,
          contentDescription = "Undo",
          tint = if (canUndo) TextPrimary else TextTertiary.copy(alpha = 0.35f),
          modifier = Modifier.size(17.dp)
        )
      }

      IconButton(
        onClick = onRedoClick,
        enabled = canRedo,
        modifier = Modifier.size(30.dp).testTag("editor_redo_button")
      ) {
        Icon(
          Icons.AutoMirrored.Filled.Redo,
          contentDescription = "Redo",
          tint = if (canRedo) TextPrimary else TextTertiary.copy(alpha = 0.35f),
          modifier = Modifier.size(17.dp)
        )
      }

      IconButton(
        onClick = onSplit,
        modifier = Modifier.size(30.dp).testTag("timeline_quick_split")
      ) {
        Icon(
          Icons.Default.CallSplit,
          contentDescription = "Split",
          tint = CyanAccent,
          modifier = Modifier.size(17.dp)
        )
      }

      IconButton(
        onClick = onDelete,
        modifier = Modifier.size(30.dp).testTag("timeline_quick_delete")
      ) {
        Icon(
          Icons.Default.Delete,
          contentDescription = "Delete",
          tint = RedAccent,
          modifier = Modifier.size(17.dp)
        )
      }
    }
  }
}

// TIMELINE WITH TIMESTAMPS: 40-50dp
@Composable
private fun TimelineTimestampsRow(
  currentPosMs: Long,
  totalDurationMs: Long,
  isMultiTrackView: Boolean = false,
  onToggleMultiTrackView: (() -> Unit)? = null
) {
  val total = totalDurationMs.coerceAtLeast(1000L)
  val safePos = currentPosMs.coerceIn(0L, total)

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .height(45.dp)
      .background(Color.Black)
      .padding(horizontal = 14.dp, vertical = 6.dp)
      .testTag("timeline_container"),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Text(
      text = "${formatDurationShort(safePos)} / ${formatDurationShort(total)}",
      color = Color.White,
      fontSize = 12.sp,
      fontWeight = FontWeight.Medium,
      modifier = Modifier.testTag("time_display")
    )

    Text(
      text = "•",
      color = Color.White.copy(alpha = 0.5f),
      modifier = Modifier.padding(horizontal = 6.dp)
    )

    // Timestamps around current time
    val step = (total / 5).coerceAtLeast(2000L)
    val times = listOf(
      (safePos - step).coerceAtLeast(0L),
      safePos,
      (safePos + step).coerceAtMost(total)
    )

    Row(
      modifier = Modifier.weight(1f),
      horizontalArrangement = Arrangement.SpaceEvenly,
      verticalAlignment = Alignment.CenterVertically
    ) {
      times.forEachIndexed { index, timeMs ->
        Text(
          text = formatDurationShort(timeMs),
          color = if (index == 1) CyanAccent else Color.White.copy(alpha = 0.6f),
          fontSize = 10.sp,
          fontWeight = if (index == 1) FontWeight.Bold else FontWeight.Normal
        )
      }
    }

    // Toggle Multi-Track vs Compact View Pill
    Surface(
      shape = RoundedCornerShape(12.dp),
      color = if (isMultiTrackView) StudioSurfaceVariant else StudioDarkBg,
      border = BorderStroke(1.dp, if (isMultiTrackView) CyanAccent else StudioBorder),
      modifier = Modifier
        .clickable { onToggleMultiTrackView?.invoke() }
        .testTag("timeline_mode_toggle")
    ) {
      Row(
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        Icon(
          imageVector = if (isMultiTrackView) Icons.Default.ViewAgenda else Icons.Default.Tune,
          contentDescription = null,
          tint = if (isMultiTrackView) CyanAccent else AudioTrackColor,
          modifier = Modifier.size(13.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
          text = if (isMultiTrackView) "Multi-Track" else "Envelopes",
          style = MaterialTheme.typography.labelSmall.copy(
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White
          )
        )
      }
    }
  }
}

// FILM STRIP THUMBNAILS: 80-100dp
@Composable
private fun FilmstripThumbnailsRow(
  timeline: Timeline,
  currentPosMs: Long,
  onSeek: (Long) -> Unit,
  onScrollLeft: () -> Unit,
  onAddMedia: () -> Unit
) {
  val totalDuration = timeline.totalDurationMs.coerceAtLeast(2000L)
  val frameIntervalMs = 500L
  val frameCount = ((totalDuration / frameIntervalMs) + 1).toInt().coerceIn(8, 60)

  val scrollState = rememberScrollState()

  LaunchedEffect(currentPosMs) {
    val progress = (currentPosMs.toFloat() / totalDuration.toFloat()).coerceIn(0f, 1f)
    val targetScroll = (scrollState.maxValue * progress).toInt()
    if (!scrollState.isScrollInProgress) {
      scrollState.scrollTo(targetScroll)
    }
  }

  Row(
    modifier = Modifier
      .fillMaxWidth()
      .height(90.dp)
      .background(Color.Black)
      .testTag("filmstrip_scroll"),
    verticalAlignment = Alignment.CenterVertically
  ) {
    // Left scroll button
    IconButton(
      onClick = onScrollLeft,
      modifier = Modifier
        .width(48.dp)
        .fillMaxHeight()
        .testTag("scroll_left_btn")
    ) {
      Icon(
        imageVector = Icons.Default.ChevronLeft,
        contentDescription = "Scroll Left",
        tint = Color.White,
        modifier = Modifier.size(28.dp)
      )
    }

    // Scrollable Thumbnails container
    Row(
      modifier = Modifier
        .weight(1f)
        .fillMaxHeight()
        .horizontalScroll(scrollState)
        .padding(vertical = 4.dp)
        .testTag("filmstrip_container"),
      horizontalArrangement = Arrangement.spacedBy(4.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      for (i in 0 until frameCount) {
        val frameTimeMs = (i * frameIntervalMs).coerceAtMost(totalDuration)
        val isCurrentFrame = kotlin.math.abs(currentPosMs - frameTimeMs) < frameIntervalMs

        val activeClip = timeline.videoClips.find { c ->
          frameTimeMs >= c.timelineStartMs && frameTimeMs < (c.timelineStartMs + c.durationMs)
        } ?: timeline.overlayClips.find { c ->
          frameTimeMs >= c.timelineStartMs && frameTimeMs < (c.timelineStartMs + c.durationMs)
        }

        FilmstripThumbnailCell(
          frameIndex = i,
          frameTimeMs = frameTimeMs,
          isCurrentFrame = isCurrentFrame,
          activeClip = activeClip,
          onSeek = onSeek
        )
      }
    }

    // Right add button
    IconButton(
      onClick = onAddMedia,
      modifier = Modifier
        .width(48.dp)
        .fillMaxHeight()
        .testTag("add_btn")
    ) {
      Icon(
        imageVector = Icons.Default.Add,
        contentDescription = "Add Media",
        tint = CyanAccent,
        modifier = Modifier.size(28.dp)
      )
    }
  }
}

@Composable
private fun FilmstripThumbnailCell(
  frameIndex: Int,
  frameTimeMs: Long,
  isCurrentFrame: Boolean,
  activeClip: VideoClip?,
  onSeek: (Long) -> Unit
) {
  val context = LocalContext.current
  val sourceTimeMs = remember(activeClip, frameTimeMs) {
    if (activeClip != null) {
      activeClip.timelineToSourceMs(frameTimeMs)
    } else frameTimeMs
  }

  var thumbnailBitmap by remember(activeClip?.uri, sourceTimeMs) {
    val key = VideoThumbnailManager.makeKey(activeClip?.uri ?: "", sourceTimeMs, 140, 140)
    mutableStateOf(VideoThumbnailManager.getCachedThumbnail(key))
  }

  LaunchedEffect(activeClip?.uri, sourceTimeMs) {
    if (activeClip?.uri?.isNotEmpty() == true && thumbnailBitmap == null) {
      VideoThumbnailManager.requestThumbnail(
        context = context,
        uri = activeClip.uri,
        sourceTimeMs = sourceTimeMs,
        targetWidth = 140,
        targetHeight = 140,
        isVideo = activeClip.isVideo
      ) { bmp ->
        thumbnailBitmap = bmp
      }
    }
  }

  Box(
    modifier = Modifier
      .width(72.dp)
      .height(82.dp)
      .clip(RoundedCornerShape(6.dp))
      .background(Color(0xFF1E293B))
      .border(
        width = if (isCurrentFrame) 2.dp else 1.dp,
        color = if (isCurrentFrame) CyanAccent else Color(0xFF334155),
        shape = RoundedCornerShape(6.dp)
      )
      .clickable { onSeek(frameTimeMs) }
  ) {
    val currentBmp = thumbnailBitmap
    if (currentBmp != null && !currentBmp.isRecycled) {
      Image(
        bitmap = currentBmp.asImageBitmap(),
        contentDescription = "Frame ${frameIndex + 1}",
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize()
      )
    } else if (activeClip?.uri?.isNotEmpty() == true) {
      AsyncImage(
        model = activeClip.uri,
        contentDescription = "Frame ${frameIndex + 1}",
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize()
      )
    } else {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .background(
            Brush.linearGradient(
              listOf(
                Color(0xFF0F172A),
                Color(0xFF1E293B),
                Color(0xFF0F172A)
              )
            )
          )
          .padding(4.dp),
        verticalArrangement = Arrangement.SpaceBetween,
        horizontalAlignment = Alignment.CenterHorizontally
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween
        ) {
          Box(modifier = Modifier.size(3.dp).background(Color.White.copy(alpha = 0.3f)))
          Box(modifier = Modifier.size(3.dp).background(Color.White.copy(alpha = 0.3f)))
        }
        Icon(
          imageVector = Icons.Default.Movie,
          contentDescription = null,
          tint = if (isCurrentFrame) CyanAccent else Color.White.copy(alpha = 0.4f),
          modifier = Modifier.size(20.dp)
        )
        Text(
          text = formatDurationShort(frameTimeMs),
          color = if (isCurrentFrame) CyanAccent else Color.White.copy(alpha = 0.6f),
          fontSize = 9.sp,
          fontWeight = FontWeight.Medium
        )
      }
    }

    if (isCurrentFrame) {
      Box(
        modifier = Modifier
          .align(Alignment.BottomCenter)
          .fillMaxWidth()
          .height(3.dp)
          .background(CyanAccent)
      )
    }
  }
}

// BOTTOM TOOLBAR: Editor Tools + Edit Tools Mode + More Dialog + Dedicated Text Tools
@Composable
private fun EditorBottomToolbar(
  tools: List<EditorToolItem>,
  activeTab: EditorToolbarTab?,
  isEditToolsOpen: Boolean,
  isTextToolsOpen: Boolean,
  activeTextToolModal: TextToolCategory?,
  selectedElement: SelectedTrackElement?,
  onOpenEditTools: () -> Unit,
  onCloseEditTools: () -> Unit,
  onSelectTextTool: (TextToolCategory) -> Unit,
  onCloseTextTools: () -> Unit,
  onToolClick: (EditorToolItem) -> Unit,
  onMoreClick: () -> Unit,
  onOpenOpacityDialog: () -> Unit,
  onAddOverlay: () -> Unit,
  viewModel: StudioViewModel
) {
  if (isTextToolsOpen) {
    // Dedicated Text Tools Bottom Navigation:
    // Replaces the previous main editor bottom navigation completely when "Text ✏️" is selected!
    // Contains exactly:
    // 1. Auto Captions
    // 2. Add Text
    // 3. Text Templates
    TextToolsBottomBar(
      activeTool = activeTextToolModal,
      onSelectTool = onSelectTextTool,
      onBackToMainMenu = onCloseTextTools
    )
  } else if (isEditToolsOpen) {
    // Edit Tools Mode: Show all 36 tools in ONE horizontal row with Back arrow at start
    val currentPosMs by viewModel.timelineEngine.currentPositionMs.collectAsState()
    val toolContext = androidx.compose.ui.platform.LocalContext.current
    var stabilizeClipId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val stabilizeAnalysis by viewModel.stabilizeAnalysis.collectAsState()
    // Engine actions return false when nothing could be applied (no clip selected, locked track...).
    // Tell the user instead of silently doing nothing.
    val runAction: (String, () -> Boolean) -> Unit = { what, action ->
      if (!action()) {
        android.widget.Toast.makeText(toolContext, "Select a clip first: $what", android.widget.Toast.LENGTH_SHORT).show()
      }
    }

    // Read at composition time (a composable call is not allowed inside remember{}): keeps the
    // Reverse tile label in sync with the real job running in the ViewModel.
    val reverseToolRunning by viewModel.reverseState.collectAsState()

    // ENHANCE VOICE: the tool tile shows whether the selected clip is currently enhanced, so the
    // user gets the ON/OFF state at a glance instead of a silent success toast. Keyed on the
    // timeline too, because a toggle changes the clip without changing the selection.
    val enhanceTimeline by viewModel.timelineEngine.timeline.collectAsState()
    val enhanceVoiceActive = remember(selectedElement, enhanceTimeline) {
      viewModel.timelineEngine.isEnhanceActiveForSelection()
    }

    val stabilizeActive = viewModel.getSelectedVideoClip()?.stabilize != null &&
      (selectedElement == null || selectedElement is SelectedTrackElement.Video)
    stabilizeClipId?.let { id ->
      StabilizeDialog(viewModel, id, enhanceTimeline.videoClips.find { it.id == id }) { stabilizeClipId = null }
    }
    val editToolItems = remember(selectedElement, activeTab, reverseToolRunning, enhanceVoiceActive, stabilizeActive, stabilizeAnalysis.running) {
      listOf(
        FuturisticNavItemData(
          id = "split",
          label = "Split",
          icon = Icons.Default.ContentCut,
          theme = NavItemThemes.Edit,
          isSelected = false,
          testTag = "tool_split_btn",
          onClick = { runAction("Split") { viewModel.timelineEngine.splitSelectedClipAtPlayhead() } }
        ),
        FuturisticNavItemData(
          id = "volume",
          label = "Volume",
          icon = Icons.Default.VolumeUp,
          theme = NavItemThemes.Audio,
          isSelected = activeTab == EditorToolbarTab.VOLUME,
          testTag = "tool_volume_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.VOLUME) }
        ),
        FuturisticNavItemData(
          id = "delete",
          label = "Delete",
          icon = Icons.Default.Delete,
          theme = NavItemThemes.DefaultSlate,
          isSelected = false,
          testTag = "tool_delete_btn",
          onClick = { runAction("Delete") { viewModel.timelineEngine.deleteSelected() } }
        ),
        FuturisticNavItemData(
          id = "animations",
          label = "Animations",
          icon = Icons.Default.AutoAwesome,
          theme = NavItemThemes.Animations,
          isSelected = activeTab == EditorToolbarTab.ANIMATIONS,
          testTag = "tool_animations_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.ANIMATIONS) }
        ),
        FuturisticNavItemData(
          id = "pro_motion",
          label = "Pro Motion",
          icon = Icons.Default.Route,
          theme = NavItemThemes.Animations,
          isSelected = activeTab == EditorToolbarTab.ADVANCED_ANIMATION,
          testTag = "tool_pro_motion_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.ADVANCED_ANIMATION) }
        ),
        FuturisticNavItemData(
          id = "speed",
          label = "Speed",
          icon = Icons.Default.Speed,
          theme = NavItemThemes.Speed,
          isSelected = activeTab == EditorToolbarTab.SPEED,
          testTag = "tool_speed_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.SPEED) }
        ),
        FuturisticNavItemData(
          id = "color_grade",
          label = "Color",
          icon = Icons.Default.Tune,
          theme = NavItemThemes.Effects,
          isSelected = activeTab == EditorToolbarTab.COLOR_GRADE,
          testTag = "tool_color_grade_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.COLOR_GRADE) }
        ),
        FuturisticNavItemData(
          id = "beats",
          label = "Smart",
          icon = Icons.Default.GraphicEq,
          theme = NavItemThemes.AI,
          isSelected = activeTab == EditorToolbarTab.SMART,
          testTag = "tool_beats_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.SMART) }
        ),
        FuturisticNavItemData(
          id = "tracking",
          label = "Tracking",
          icon = Icons.Default.TrackChanges,
          theme = NavItemThemes.AI,
          isSelected = activeTab == EditorToolbarTab.MOTION_TRACKING,
          testTag = "tool_tracking_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.MOTION_TRACKING) }
        ),
        FuturisticNavItemData(
          id = "aivideo",
          label = "AI Suite",
          icon = Icons.Default.Psychology,
          theme = NavItemThemes.AI,
          isSelected = activeTab == EditorToolbarTab.AI,
          testTag = "tool_aivideo_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.AI) }
        ),
        FuturisticNavItemData(
          id = "crop",
          label = "Crop",
          icon = Icons.Default.Crop,
          theme = NavItemThemes.Edit,
          isSelected = activeTab == EditorToolbarTab.CROP,
          testTag = "tool_crop_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.CROP) }
        ),
        FuturisticNavItemData(
          id = "duplicate",
          label = "Duplicate",
          icon = Icons.Default.ContentCopy,
          theme = NavItemThemes.Edit,
          isSelected = false,
          testTag = "tool_duplicate_btn",
          onClick = { runAction("Duplicate") { viewModel.timelineEngine.duplicateSelected() } }
        ),
        FuturisticNavItemData(
          id = "replace",
          label = "Replace",
          icon = Icons.Default.FindReplace,
          theme = NavItemThemes.Edit,
          isSelected = activeTab == EditorToolbarTab.MEDIA,
          testTag = "tool_replace_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.MEDIA) }
        ),
        FuturisticNavItemData(
          id = "overlay",
          label = "Overlay",
          icon = Icons.Default.Layers,
          theme = NavItemThemes.Overlay,
          isSelected = false,
          testTag = "tool_overlay_btn",
          onClick = onAddOverlay
        ),
        FuturisticNavItemData(
          id = "adjust",
          label = "Adjust",
          icon = Icons.Default.Tune,
          theme = NavItemThemes.Filters,
          isSelected = activeTab == EditorToolbarTab.ADJUST,
          testTag = "tool_adjust_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.ADJUST) }
        ),
        FuturisticNavItemData(
          id = "filters",
          label = "Filters",
          icon = Icons.Default.Filter,
          theme = NavItemThemes.Filters,
          isSelected = activeTab == EditorToolbarTab.FILTERS,
          testTag = "tool_filters_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.FILTERS) }
        ),
        FuturisticNavItemData(
          id = "face_ar",
          label = "Face & AR",
          icon = Icons.Default.Face,
          theme = NavItemThemes.AI,
          isSelected = activeTab == EditorToolbarTab.AR_EFFECTS,
          testTag = "tool_retouch_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.AR_EFFECTS) }
        ),
        FuturisticNavItemData(
          id = "videoquality",
          label = "Video Quality",
          icon = Icons.Default.HighQuality,
          theme = NavItemThemes.AI,
          isSelected = activeTab == EditorToolbarTab.VIDEO_QUALITY,
          testTag = "tool_videoquality_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.VIDEO_QUALITY) }
        ),
        FuturisticNavItemData(
          id = "removebg",
          label = "Remove BG",
          icon = Icons.Default.PersonRemove,
          theme = NavItemThemes.AI,
          isSelected = activeTab == EditorToolbarTab.AI_MATTING,
          testTag = "tool_removebg_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.AI_MATTING) }
        ),
        FuturisticNavItemData(
          id = "opacity",
          label = "Opacity",
          icon = Icons.Default.Opacity,
          theme = NavItemThemes.Edit,
          isSelected = false,
          testTag = "tool_opacity_btn",
          onClick = onOpenOpacityDialog
        ),
        FuturisticNavItemData(
          id = "motionblur",
          label = "Motion Blur",
          icon = Icons.Default.BlurOn,
          theme = NavItemThemes.Effects,
          isSelected = false,
          testTag = "tool_motionblur_btn",
          onClick = {
            val on = viewModel.toggleMotionBlurOnSelection()
            val msg = when (on) {
              null -> "Select a video clip first"
              true -> "Motion Blur on - blurs along movement of keyframed/animated clips"
              false -> "Motion Blur off"
            }
            android.widget.Toast.makeText(toolContext, msg, android.widget.Toast.LENGTH_SHORT).show()
          }
        ),
        FuturisticNavItemData(
          id = "stabilize",
          label = if (stabilizeAnalysis.running) "Stabilizing…" else "Stabilize",
          icon = Icons.Default.Security,
          theme = NavItemThemes.Edit,
          isSelected = stabilizeActive || stabilizeAnalysis.running,
          testTag = "tool_stabilize_btn",
          onClick = {
            val target = if (stabilizeAnalysis.running) stabilizeAnalysis.clipId else
              viewModel.getSelectedVideoClip()?.takeIf { it.isVideo &&
                (selectedElement == null || selectedElement is SelectedTrackElement.Video) }?.id
            if (target == null) android.widget.Toast.makeText(toolContext, "Select a main video clip first", android.widget.Toast.LENGTH_SHORT).show()
            else stabilizeClipId = target
          }
        ),
        FuturisticNavItemData(
          id = "transform",
          label = "Transform",
          icon = Icons.Default.Transform,
          theme = NavItemThemes.Edit,
          isSelected = activeTab == EditorToolbarTab.EDIT,
          testTag = "tool_transform_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.EDIT) }
        ),
        FuturisticNavItemData(
          id = "extractaudio",
          label = "Extract Audio",
          icon = Icons.Default.MusicNote,
          theme = NavItemThemes.Audio,
          isSelected = false,
          testTag = "tool_extractaudio_btn",
          onClick = { runAction("Extract Audio") { viewModel.timelineEngine.extractAudioFromSelectedClip() != null } }
        ),
        FuturisticNavItemData(
          id = "enhancevoice",
          label = "Enhance Voice",
          icon = Icons.Default.Mic,
          theme = NavItemThemes.Audio,
          isSelected = enhanceVoiceActive,
          testTag = "tool_enhancevoice_btn",
          onClick = {
            // Toggle the REAL loudness boost and tell the user exactly what happened: the old
            // handler silently flipped flags that preview never rendered, so the tap felt dead.
            val applied = viewModel.timelineEngine.enhanceSelectedAudio()
            val msg = when {
              !applied -> "Select a clip first: Enhance Voice"
              viewModel.timelineEngine.isEnhanceActiveForSelection() ->
                "Voice Enhanced ON — +${viewModel.timelineEngine.ENHANCE_TOOL_GAIN_DB.toInt()} dB louder, noise cleaned, clarity boosted"
              else -> "Voice enhancement OFF — original volume restored"
            }
            android.widget.Toast.makeText(toolContext, msg, android.widget.Toast.LENGTH_SHORT).show()
          }
        ),
        FuturisticNavItemData(
          id = "freeze",
          label = "Freeze",
          icon = Icons.Default.AcUnit,
          theme = NavItemThemes.Edit,
          isSelected = false,
          testTag = "tool_freeze_btn",
          onClick = { runAction("Freeze (move playhead inside the clip)") { viewModel.timelineEngine.freezeFrameAtPlayhead() } }
        ),
        FuturisticNavItemData(
          id = "reverse",
          label = if (reverseToolRunning.isRunning) "Reverse..." else "Reverse",
          icon = Icons.Default.FastRewind,
          theme = NavItemThemes.Edit,
          // Selected while its panel is open (the panel is where the real frame-level reverse is
          // started, cancelled, retried and reported) - this button no longer flips a playback flag.
          isSelected = activeTab == EditorToolbarTab.REVERSE,
          testTag = "tool_reverse_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.REVERSE) }
        ),
        FuturisticNavItemData(
          id = "mask",
          label = "Mask",
          icon = Icons.Default.Brush,
          theme = NavItemThemes.Edit,
          isSelected = activeTab == EditorToolbarTab.MASK,
          testTag = "tool_mask_btn",
          onClick = { viewModel.setActiveToolbarTab(EditorToolbarTab.MASK) }
        )
      )
    }

    FuturisticBottomNavBarContainer(
      onBackClick = onCloseEditTools,
      items = editToolItems,
      showDividers = true
    )
  } else {
    // Standard Bottom Toolbar Mode: "Edit Tools" is the FIRST item on the left
    val activeTools = remember(tools) { tools.navigationTools() }

    val editToolsNavItem = FuturisticNavItemData(
      id = "edit_tools_primary",
      label = "Edit Tools",
      icon = Icons.Default.ContentCut,
      theme = NavItemThemes.Edit,
      isSelected = false,
      testTag = "tool_edit_tools_btn",
      onClick = onOpenEditTools
    )

    val navItems = remember(activeTools, activeTab) {
      listOf(editToolsNavItem) + activeTools.map { tool ->
        FuturisticNavItemData(
          id = tool.id,
          label = tool.name,
          icon = tool.icon,
          theme = tool.theme,
          isSelected = tool.mappedTab != null && activeTab == tool.mappedTab,
          testTag = "tool_${tool.id.lowercase()}_btn",
          onClick = { onToolClick(tool) }
        )
      } + FuturisticNavItemData(
        id = "more_tools",
        label = "More",
        icon = Icons.Default.Tune,
        theme = NavItemThemes.DefaultSlate,
        isSelected = false,
        testTag = "more_btn",
        onClick = onMoreClick
      )
    }

    FuturisticBottomNavBarContainer(
      items = navItems,
      showDividers = true
    )
  }
}

@Composable
private fun MoreToolsDialog(
  tools: List<EditorToolItem>,
  onDismiss: () -> Unit,
  onSelectTool: (EditorToolItem) -> Unit
) {
  var selectedCategory by remember { mutableStateOf("All") }
  val activeTools = remember(tools) { tools.navigationTools() }
  val categories = remember(activeTools) {
    val cats = activeTools.map { it.category.replaceFirstChar { c -> c.uppercase() } }.distinct()
    listOf("All") + cats
  }
  val filteredTools = remember(activeTools, selectedCategory) {
    if (selectedCategory == "All") activeTools
    else activeTools.filter { it.category.equals(selectedCategory, ignoreCase = true) }
  }

  AlertDialog(
    onDismissRequest = onDismiss,
    containerColor = Color(0xFF0F1523),
    title = {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = "Editor Tools",
          color = Color.White,
          style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
        )
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = Color(0xFF1E283E)
        ) {
          Text(
            text = "${activeTools.size} Tools",
            color = CyanAccent,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
          )
        }
      }
    },
    text = {
      Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        // Category Filter Chips
        if (categories.size > 2) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
          ) {
            categories.forEach { cat ->
              val isSelected = selectedCategory == cat
              Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (isSelected) CyanAccent.copy(alpha = 0.2f) else Color(0xFF1B2233),
                border = BorderStroke(1.dp, if (isSelected) CyanAccent else Color(0xFF2E3852)),
                modifier = Modifier.clickable { selectedCategory = cat }
              ) {
                Text(
                  text = cat,
                  color = if (isSelected) CyanAccent else Color(0xFF9EABB8),
                  fontSize = 11.sp,
                  fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                  modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
              }
            }
          }
        }

        // Tools Grid (Displaying all editor tools)
        LazyVerticalGrid(
          columns = GridCells.Fixed(3),
          modifier = Modifier
            .fillMaxWidth()
            .height(340.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          items(filteredTools, key = { it.id }) { tool ->
            Surface(
              shape = RoundedCornerShape(12.dp),
              color = Color(0xFF1B2233),
              border = BorderStroke(1.dp, Color(0xFF2E3852)),
              modifier = Modifier
                .fillMaxWidth()
                .height(76.dp)
                .clickable { onSelectTool(tool) }
                .testTag("editor_tool_${tool.id}")
            ) {
              Column(
                modifier = Modifier
                  .fillMaxSize()
                  .padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
              ) {
                Box(
                  modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(tool.theme.bgCircle.copy(alpha = 0.85f)),
                  contentAlignment = Alignment.Center
                ) {
                  Icon(
                    imageVector = tool.icon,
                    contentDescription = tool.name,
                    tint = tool.theme.iconTint,
                    modifier = Modifier.size(18.dp)
                  )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                  text = tool.name,
                  color = Color.White,
                  fontSize = 10.5.sp,
                  fontWeight = FontWeight.Medium,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  textAlign = TextAlign.Center
                )
              }
            }
          }
        }
      }
    },
    confirmButton = {
      TextButton(onClick = onDismiss) {
        Text("Close", color = CyanAccent, fontWeight = FontWeight.Bold)
      }
    }
  )
}

private fun applyTextureViewAspectFit(
  tv: android.view.TextureView,
  videoWidth: Int,
  videoHeight: Int
) {
  val viewW = tv.width.toFloat()
  val viewH = tv.height.toFloat()
  if (viewW <= 0f || viewH <= 0f || videoWidth <= 0 || videoHeight <= 0) return

  // Contain fit (FIT), from the ONE shared rule: the picture is shown completely and centred, the
  // axis with room to spare letters. It is the same maths the GPU compositor applies to the main
  // layer (`screenFitX/Y` in GpuCompositionRenderer), so the player path and the compositor put the
  // first clip at the same size in the same canvas - no preview/export scaling drift.
  val (scaleX, scaleY) = com.example.domain.model.PreviewFit.fitAxes(
    contentWidth = videoWidth.toFloat(),
    contentHeight = videoHeight.toFloat(),
    boxWidth = viewW,
    boxHeight = viewH
  )

  val matrix = Matrix()
  matrix.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
  tv.setTransform(matrix)
}

/**
 * Sizes this node to the largest box of [aspectRatio] that fits the incoming constraints, i.e. the
 * contain layout, instead of asking `Modifier.aspectRatio()` to guess which incoming constraint is
 * the meaningful one.
 *
 * `Modifier.aspectRatio(ratio, matchHeightConstraintsFirst = true)` matches the HEIGHT first and
 * derives the width from the ratio. In a portrait editor that width is wider than the screen, so
 * for a 16:9 project the node was laid out at ~811x456 dp inside a 393 dp wide preview area: the
 * parent centres it and the left/right thirds are simply clipped away, which is the reported
 * "first clip looks zoomed out / smaller than normal". This modifier cannot overflow: it takes the
 * smaller of (area width, area height x ratio) and derives the other axis from it, which is exactly
 * [com.example.domain.model.PreviewFit.containSize].
 *
 * If the parent gives no size on one axis (an unbounded axis cannot contain anything, or a first
 * measurement pass reports zero), the ratio is resolved against the axis that IS bounded so no state
 * can collapse the preview to nothing. That is the same base rule `aspectRatio()` would have used,
 * not a second sizing policy.
 */
private fun Modifier.previewCanvasSize(aspectRatio: Float): Modifier {
  val safeAspect = if (aspectRatio.isFinite() && aspectRatio > 0f) aspectRatio else 1f
  return this.then(
    Modifier.layout { measurable, constraints ->
      val areaIsBounded =
        constraints.maxWidth != Constraints.Infinity && constraints.maxHeight != Constraints.Infinity
      val (fitWidth, fitHeight) = if (areaIsBounded) {
        com.example.domain.model.PreviewFit.containSize(
          areaWidth = constraints.maxWidth.toFloat(),
          areaHeight = constraints.maxHeight.toFloat(),
          aspect = safeAspect
        )
      } else {
        // An unbounded axis cannot contain anything: resolve the ratio against the real one instead
        // of inventing a size (this is the `aspectRatio()` fallback, not a second layout rule).
        0f to 0f
      }
      val width: Int
      val height: Int
      if (fitWidth >= 1f && fitHeight >= 1f) {
        width = kotlin.math.round(fitWidth).toInt()
        height = kotlin.math.round(fitHeight).toInt()
      } else if (constraints.maxWidth != Constraints.Infinity) {
        width = constraints.maxWidth
        height = kotlin.math.round(constraints.maxWidth / safeAspect).toInt().coerceAtLeast(0)
      } else {
        width = kotlin.math.round(constraints.maxHeight * safeAspect).toInt().coerceAtLeast(0)
        height = constraints.maxHeight
      }
      val placeable = measurable.measure(
        Constraints.fixed(width.coerceAtLeast(0), height.coerceAtLeast(0))
      )
      layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }
  )
}

@Composable
private fun SyntheticClipPreview(
  clip: VideoClip,
  currentPosMs: Long,
  colorFilter: ColorFilter? = null,
  modifier: Modifier = Modifier
) {
  val stockItem = remember(clip.uri) {
    val stockId = clip.uri.removePrefix("stock://")
    StockMediaCatalog.stockItems.find { it.id == stockId }
  }

  val (startColor, endColor, iconEmoji) = remember(clip.id, clip.name, stockItem) {
    if (stockItem != null && stockItem.uri.isNotBlank()) {
      Triple(Color(stockItem.gradientStart), Color(stockItem.gradientEnd), stockItem.iconEmoji)
    } else {
      Triple(Color(0xFF1E293B), Color(0xFF0F172A), "🎬")
    }
  }

  val relativeClipPosMs = (currentPosMs - clip.timelineStartMs).coerceIn(0L, clip.durationMs)
  val progress = if (clip.durationMs > 0) relativeClipPosMs.toFloat() / clip.durationMs else 0f

  val filterAppliedModifier = if (colorFilter != null) {
    modifier.drawWithContent {
      drawIntoCanvas { canvas ->
        val paint = androidx.compose.ui.graphics.Paint().apply {
          this.colorFilter = colorFilter
        }
        canvas.saveLayer(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height), paint)
        drawContent()
        canvas.restore()
      }
    }
  } else {
    modifier
  }

  Box(
    modifier = filterAppliedModifier
      .background(Brush.linearGradient(listOf(startColor, endColor)))
      .drawBehind {
        val scanY = size.height * ((progress * 3f) % 1f)
        drawLine(
          color = Color.White.copy(alpha = 0.08f),
          start = Offset(0f, scanY),
          end = Offset(size.width, scanY),
          strokeWidth = 3f
        )
      },
    contentAlignment = Alignment.Center
  ) {
    Column(
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.Center,
      modifier = Modifier.padding(16.dp)
    ) {
      Box(
        modifier = Modifier
          .size(52.dp)
          .clip(CircleShape)
          .background(Color.Black.copy(alpha = 0.35f))
          .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape),
        contentAlignment = Alignment.Center
      ) {
        Text(text = iconEmoji, fontSize = 24.sp)
      }
      Spacer(modifier = Modifier.height(8.dp))
      Text(
        text = clip.name,
        color = Color.White,
        fontWeight = FontWeight.Bold,
        fontSize = 14.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
      )
      Spacer(modifier = Modifier.height(4.dp))
      Surface(
        color = Color.Black.copy(alpha = 0.45f),
        shape = RoundedCornerShape(12.dp)
      ) {
        Text(
          text = "${formatDurationShort(relativeClipPosMs)} / ${formatDurationShort(clip.durationMs)}",
          color = CyanAccent,
          fontSize = 11.sp,
          fontWeight = FontWeight.Medium,
          modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
      }
    }
  }
}
