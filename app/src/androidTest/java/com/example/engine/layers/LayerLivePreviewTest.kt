package com.example.engine.layers

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.example.domain.model.*
import com.example.engine.export.AsyncFramePipelineEngine
import com.example.engine.export.ExportConfig
import com.example.engine.export.TestMp4Factory
import com.example.ui.AppScreen
import com.example.ui.StudioViewModel
import com.example.ui.screens.EditorScreen
import com.example.ui.screens.VideoPreviewSurface
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** The real editor collector, transport and preview surface stay mounted across every edit. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 26) // window PixelCopy via captureToImage
class LayerLivePreviewTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
  private lateinit var vm: StudioViewModel
  private val engine get() = vm.timelineEngine
  private val playback get() = vm.playbackEngine
  private lateinit var dir: File

  private var previewTag = "live"

  private fun mount(playerFallback: Boolean, fullEditor: Boolean = false) {
    val duration = if (fullEditor) 3_000L else 15_000L
    dir = File(rule.activity.cacheDir, "layer-live-${System.nanoTime()}").apply { mkdirs() }
    val video = TestMp4Factory.write(File(dir, "green-left.mp4"), duration, duration, TestMp4Factory.Picture.GREEN_SCREEN)
    val photo = File(dir, "red.png")
    Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888).apply {
      eraseColor(Color.RED)
      photo.outputStream().use { compress(Bitmap.CompressFormat.PNG, 100, it) }
      recycle()
    }
    val movie = VideoClip(id = "video", name = "Video", uri = Uri.fromFile(video).toString(), width = 320,
      height = 240, durationMs = duration, sourceEndMs = duration, hasAudio = true, volume = 0.55f)
    val still = movie.copy(id = "photo", name = "Photo", uri = Uri.fromFile(photo).toString(), isVideo = false,
      hasAudio = false, mimeType = "image/png")
    val timeline = Timeline(
      aspectRatio = AspectRatio.RATIO_4_3,
      videoClips = if (!playerFallback) listOf(movie) else listOf(still,
        // A real unsupported-source gate, not a mocked-out renderer. It is never at the probe time.
        movie.copy(id = "later", uri = "sample://later", timelineStartMs = duration)),
      overlayClips = listOf((if (playerFallback) movie else still).copy(trackIndex = 1)),
      textClips = listOf(TextClip(id = "text", text = "LAYER", posY = 0f, fontSizeSp = 70f,
        textColor = 0xFFFFFF00, hasBackground = true, backgroundColor = 0xFFFFFF00, isHidden = true, durationMs = duration)),
      stickerClips = listOf(StickerClip(id = "sticker", emojiOrAsset = "■", scale = 2f, isHidden = true, durationMs = duration)),
      shapeClips = listOf(ShapeClip(id = "shape", durationMs = duration, width = 320f, height = 240f,
        fillColor = 0xFF0000FF, strokeWidth = 0f))
    )
    rule.runOnUiThread {
      vm = ViewModelProvider(rule.activity)[StudioViewModel::class.java]
      engine.loadTimeline(if (fullEditor) timeline.copy(textClips = emptyList(), stickerClips = emptyList()) else timeline)
      vm.navigateTo(AppScreen.EDITOR)
      vm.seekTo(500)
    }
    previewTag = if (fullEditor) "video_preview" else "live"
    rule.setContent {
      if (fullEditor) {
        EditorScreen(vm)
        return@setContent
      }
      val project by engine.timeline.collectAsState()
      val playing by engine.isPlaying.collectAsState()
      val overlayIds by playback.overlayPlayerIds.collectAsState()
      val playhead = engine.currentPositionMs.collectAsState()
      VideoPreviewSurface(timeline = project, playheadState = playhead, isPlaying = playing,
        aspectRatio = project.aspectRatio, playbackEngine = playback, player = playback.player,
        overlayPlayerIds = overlayIds, onBindOverlaySurface = playback::bindOverlaySurface,
        onGetOverlayPlayer = playback::getOverlayPlayer, modifier = Modifier.size(240.dp, 180.dp).testTag("live"))
    }
    if (!playerFallback) rule.waitUntil(8_000) { (playback.compositorStats()?.renderedFrames ?: 0L) > 0L }
    expectPixel(Color.BLUE)
    assertEquals(!playerFallback, playback.compositorActive.value)
  }

  private fun near(a: Int, b: Int) = abs(Color.red(a) - Color.red(b)) < 36 &&
    abs(Color.green(a) - Color.green(b)) < 36 && abs(Color.blue(a) - Color.blue(b)) < 36

  // Deliberately off-centre: inside the green half of the movie AND the shape AND the PIP.
  private fun pixel(bitmap: Bitmap) = bitmap.getPixel(bitmap.width * 9 / 20, bitmap.height / 2)

  private fun expectPixel(expected: Int): Int {
    var seen = 0
    rule.waitUntil(8_000) {
      val bitmap = rule.onNodeWithTag(previewTag).captureToImage().asAndroidBitmap()
      try { seen = pixel(bitmap); near(seen, expected) } finally { bitmap.recycle() }
    }
    return seen
  }

  @Test fun mountedEditorLayerControlsChangeTheHeldPreview() {
    mount(playerFallback = false, fullEditor = true)
    val held = engine.currentPositionMs.value
    fun click(tag: String) { rule.onNodeWithTag(tag, useUnmergedTree = true).performClick() }
    fun edit(id: String, control: String, expected: Int) {
      click("top_layers_btn")
      click("layer_row_$id")
      val before = requireNotNull(playback.compositorStats()).renderedFrames
      click(control)
      // Require presentation while the real panel is STILL open. Close it only so PixelCopy
      // samples the picture, not the panel that covers it on a phone-sized screen.
      rule.waitUntil(8_000) { (playback.compositorStats()?.renderedFrames ?: 0L) > before }
      click("layers_close_btn")
      expectPixel(expected)
      assertEquals(held, engine.currentPositionMs.value)
    }
    edit("shape", "layer_send_backward", Color.RED)
    edit("shape", "layer_bring_forward", Color.BLUE)
    edit("video", "layer_bring_to_front", Color.GREEN)
    edit("video", "layer_send_to_back", Color.BLUE)
    edit("shape", "layer_visibility_shape", Color.RED)
    click("top_undo_btn"); expectPixel(Color.BLUE)
    click("top_redo_btn"); expectPixel(Color.RED)
    edit("shape", "layer_visibility_shape", Color.BLUE)
  }

  @Test fun textAndStickerHideAndShowChangeTheHeldPictureNotJustTheirRows() {
    mount(playerFallback = true)
    val held = engine.currentPositionMs.value
    // A monochrome square uses the ordinary sticker glyph rasterizer, not a mock renderer.
    rule.runOnUiThread { engine.toggleClipHide("sticker") }
    expectPixel(Color.BLACK)
    rule.runOnUiThread { engine.toggleClipHide("text") }; expectPixel(Color.YELLOW)
    rule.runOnUiThread { engine.toggleClipHide("text") }; expectPixel(Color.BLACK)
    rule.runOnUiThread { engine.toggleClipHide("sticker") }; expectPixel(Color.BLUE)
    assertEquals(held, engine.currentPositionMs.value)
  }

  @Test fun editsReachPresentedFramesAndTheSavedMovieWithoutRestartingTransport() {
    mount(playerFallback = false)
    val held = engine.currentPositionMs.value
    rule.runOnUiThread { assertTrue(engine.sendLayerBackward("shape")) }; expectPixel(Color.RED)
    rule.runOnUiThread { assertTrue(engine.bringLayerForward("shape")) }; expectPixel(Color.BLUE)
    rule.runOnUiThread { assertTrue(engine.bringLayerToFront("video")) }; expectPixel(Color.GREEN)
    rule.runOnUiThread { assertTrue(engine.sendLayerToBack("video")) }; expectPixel(Color.BLUE)
    rule.runOnUiThread { engine.toggleClipHide("shape") }; expectPixel(Color.RED)
    rule.runOnUiThread { engine.toggleClipHide("photo") }; expectPixel(Color.GREEN)
    rule.runOnUiThread { engine.toggleClipHide("video") }; expectPixel(Color.BLACK)
    rule.runOnUiThread { assertTrue(engine.undo()) }; expectPixel(Color.GREEN)
    rule.runOnUiThread { assertTrue(engine.redo()) }; expectPixel(Color.BLACK)
    rule.runOnUiThread { engine.toggleClipHide("video") }; expectPixel(Color.GREEN)
    assertEquals(held, engine.currentPositionMs.value)
    assertEquals(held, playback.compositorStats()?.lastPositionMs)
    rule.runOnUiThread {
      assertEquals(0.55f, playback.player.volume, 0.001f)
      engine.play()
    }
    rule.waitUntil(4_000) { engine.currentPositionMs.value > held + 100 }
    val seeks = AtomicInteger()
    val listener = object : Player.Listener {
      override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK) seeks.incrementAndGet()
      }
    }
    val start = engine.currentPositionMs.value
    val player = rule.runOnUiThread { playback.player.also { it.addListener(listener) } }
    rule.runOnUiThread { engine.toggleClipHide("photo") }; expectPixel(Color.RED)
    rule.runOnUiThread { assertTrue(engine.bringLayerForward("video")) }; expectPixel(Color.GREEN)
    rule.runOnUiThread { assertTrue(engine.sendLayerBackward("video")) }; expectPixel(Color.RED)
    rule.runOnUiThread { assertTrue(engine.bringLayerToFront("video")) }; expectPixel(Color.GREEN)
    rule.runOnUiThread { assertTrue(engine.sendLayerToBack("video")) }; expectPixel(Color.RED)
    rule.runOnUiThread { assertTrue(engine.bringLayerToFront("video")) }; expectPixel(Color.GREEN)
    rule.runOnUiThread { engine.toggleClipHide("video") }
    val live = expectPixel(Color.RED)
    rule.runOnUiThread {
      player.removeListener(listener)
      assertSame(player, playback.player)
      assertEquals(0f, player.volume, 0.001f)
      assertTrue(engine.isPlaying.value && playback.engineController.timelineSyncManager.isPlaying)
      assertTrue(engine.currentPositionMs.value > start)
      val picturePts = requireNotNull(playback.compositorStats()).lastPositionMs
      // This clip starts at t=0, 1x, with audio: the player's source PTS is timeline PTS.
      assertTrue("presented frame $picturePts vs audio source ${player.currentPosition}",
        abs(picturePts - player.currentPosition) < 250L)
      assertEquals("unexpected seek during a running layer edit", 0, seeks.get())
      engine.pause()
      playback.suspendPreviewForExport()
    }
    val snapshot = engine.timeline.value
    val ptsUs = engine.currentPositionMs.value * 1000L
    val file = File(dir, "edited.mp4")
    runBlocking { AsyncFramePipelineEngine(rule.activity.applicationContext).export(snapshot,
      ExportConfig(resolution = Resolution.RES_480P, frameRate = FrameRate.FPS_30), file, sizeOverride = 320 to 240) }
    val reader = MediaMetadataRetriever()
    try {
      reader.setDataSource(file.absolutePath)
      val encoded = requireNotNull(reader.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST))
      try { assertTrue("MP4 differs from the presented preview", near(pixel(encoded), live)) } finally { encoded.recycle() }
    } finally { reader.release() }
  }

  @Test fun fallbackReordersMainAndPipAndShowsAPausedVideoAfterItsSurfaceRebinds() {
    mount(playerFallback = true)
    val held = engine.currentPositionMs.value
    rule.runOnUiThread { engine.toggleClipHide("shape") }; expectPixel(Color.GREEN)
    rule.runOnUiThread { engine.toggleClipHide("video") }; expectPixel(Color.RED)
    // No play, scrub or seek between show and pixel capture.
    rule.runOnUiThread { engine.toggleClipHide("video") }; expectPixel(Color.GREEN)
    rule.runOnUiThread { assertTrue(engine.bringLayerToFront("photo")) }; expectPixel(Color.RED)
    rule.runOnUiThread { assertTrue(engine.sendLayerToBack("photo")) }; expectPixel(Color.GREEN)
    rule.runOnUiThread { engine.toggleClipHide("shape") }; expectPixel(Color.BLUE)
    assertEquals(held, engine.currentPositionMs.value)
    assertFalse(playback.compositorActive.value)
  }

  @After fun close() {
    if (::vm.isInitialized) rule.runOnUiThread { vm.navigateTo(AppScreen.HOME); playback.suspendPreviewForExport() }
    if (::dir.isInitialized) dir.deleteRecursively()
  }
}
