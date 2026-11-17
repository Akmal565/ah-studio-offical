package com.example.engine.effects.master

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.engine.effects.AndroidTestContextHolder
import com.example.engine.effects.LookVerificationReport
import com.example.engine.effects.thumbnails.BLANK_MEAN_MAX
import com.example.engine.effects.thumbnails.EffectThumbnailPipeline
import com.example.engine.ai.MlKitDetectorPool
import com.example.engine.ai.cutout.SegmentationAvailability
import com.example.engine.ai.cutout.SubjectMaskWorker
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.PoseLandmark
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * DEVICE reproduction of the "Body Effects gallery shows blank black cards" bug, against the REAL
 * thumbnail pipeline — the exact code the gallery runs.
 *
 * Every ACTIVE Body preset is rendered through [EffectThumbnailPipeline.renderThumbnail] on a
 * real frame of the bundled person video (the same asset the Body Effects pipeline device test
 * uses), and the produced thumbnails are asserted at the PIXEL level:
 *
 *  1. every preset renders something (null = the honest-fallback path, a gallery regression);
 *  2. no thumbnail is blank/black — a rendered frame must carry real picture content;
 *  3. every thumbnail actually differs from the untouched source frame (the effect was drawn);
 *  4. presets are visually distinguishable (no generic image shared across cards);
 *  5. a second render is served from the disk cache and is still non-blank (cache self-heal
 *     must never serve black entries — the historical black-card persistence bug).
 *
 * A failure here is the black-card bug reproducing on the device; the per-preset diagnostics
 * (brightness, diff vs source, pairwise distances) land in the verification report for CI evidence.
 * The same guarantees are asserted for the VIDEO presets (the user-visible ask: the Video Effects
 * panel must show the same live rendered cards as the Body Effects panel — icons are a failure).
 */
@RunWith(AndroidJUnit4::class)
class EffectThumbnailPipelineDeviceTest {

  private val context get() = AndroidTestContextHolder.context!!
  private lateinit var personVideo: File

  private companion object {
    const val CLIP_W = 480
    const val CLIP_H = 840
    const val CLIP_MS = 4_000L
    /** Pairwise mean-diff floor: two different presets on the same frame differ more than this. */
    const val PAIRWISE_MIN_MEAN_DIFF = 0.2f
    /** Video colour grades can be subtle; the floor stays honest but lower than the body one. */
    const val VIDEO_PAIRWISE_MIN_MEAN_DIFF = 0.1f
    /** Aligned loop frames sampled per preset for the video pairwise distinctness floor. */
    const val PAIRWISE_FRAME_SAMPLES = 6
  }

  @Before
  fun setUp() {
    AndroidTestContextHolder.context = InstrumentationRegistry.getInstrumentation().targetContext
    personVideo = File(context.cacheDir, "person_body_asset_thumbs.mp4")
    if (!personVideo.exists() || personVideo.length() == 0L) {
      val instrumentation = InstrumentationRegistry.getInstrumentation()
      instrumentation.context.assets.open("person_body.mp4").use { input ->
        FileOutputStream(personVideo).use { output -> input.copyTo(output) }
      }
    }
    check(personVideo.length() > 10_000L) { "person test video asset packaging broken" }
    // Warm the person-segmentation model before the renders: mask presets block on it.
    SubjectMaskWorker.ensureProbed(context.applicationContext)
    val deadline = System.currentTimeMillis() + 90_000L
    var state = SubjectMaskWorker.availability.value
    while (state is SegmentationAvailability.Checking && System.currentTimeMillis() < deadline) {
      Thread.sleep(500)
      state = SubjectMaskWorker.availability.value
    }
    LookVerificationReport.section("Effect thumbnail pipeline (device, real renders)")
    LookVerificationReport.line("stamp=${LookVerificationReport.stamp()} segmentation=$state")
  }

  @After
  fun tearDown() {
    EffectThumbnailPipeline.clearCache(context)
    runCatching { personVideo.delete() }
  }

  private fun sourceFrame(): EffectThumbnailPipeline.SourceFrame {
    // The eye-anchored pose presets (Flame Eyes / Lightning Eyes) honestly draw nothing on a
    // frame whose landmarks fail the 0.35 likelihood gate — and the pipeline correctly refuses
    // to fake a thumbnail for them. Scan a few timestamps and render on the first frame where
    // the SAME detector the pipeline uses finds both eyes, so the test exercises the feature on
    // a frame the gallery could actually pick; a gallery opened on a person-less frame falls
    // back honestly, which is the documented behaviour, not a bug.
    var best: Bitmap? = null
    var chosenMs = -1L
    var fallback: Bitmap? = null
    outer@ for (ms in longArrayOf(500L, 1_500L, 2_500L, 1_000L, 2_000L, 3_000L)) {
      val r = MediaMetadataRetriever()
      r.setDataSource(personVideo.absolutePath)
      val bmp = r.getFrameAtTime(ms * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
      r.release()
      if (bmp == null) continue
      if (fallback == null) fallback = bmp
      val eyes = runCatching {
        val pose = Tasks.await(
          MlKitDetectorPool.poseDetector().process(InputImage.fromBitmap(bmp, 0)), 8L,
          java.util.concurrent.TimeUnit.SECONDS
        )
        val l = pose.getPoseLandmark(PoseLandmark.LEFT_EYE)
        val rr = pose.getPoseLandmark(PoseLandmark.RIGHT_EYE)
        l != null && rr != null && l.inFrameLikelihood >= 0.35f && rr.inFrameLikelihood >= 0.35f
      }.getOrDefault(false)
      LookVerificationReport.line("source-frame scan ${ms}ms: eyesDetected=$eyes")
      if (eyes) { best = bmp; chosenMs = ms; break@outer }
    }
    val frame = (best ?: fallback) ?: throw AssertionError("no frame in the person test video")
    LookVerificationReport.line("source frame chosen: ${if (chosenMs >= 0) "${chosenMs}ms" else "fallback (no eyes found)"}")
    return EffectThumbnailPipeline.SourceFrame("device_thumb_test@$chosenMs", frame)
  }

  /** The untouched source picture scaled to the tile size — the honest diff baseline. */
  private fun sourceTile(source: EffectThumbnailPipeline.SourceFrame): Bitmap =
    Bitmap.createScaledBitmap(
      source.bitmap!!, EffectThumbnailPipeline.TILE_W, EffectThumbnailPipeline.TILE_H, true
    )

  private fun meanDiff(a: Bitmap, b: Bitmap): Float {
    if (a.width != b.width || a.height != b.height) return Float.MAX_VALUE
    val pa = IntArray(a.width * a.height)
    val pb = IntArray(b.width * b.height)
    a.getPixels(pa, 0, a.width, 0, 0, a.width, a.height)
    b.getPixels(pb, 0, b.width, 0, 0, b.width, b.height)
    var total = 0L
    for (i in pa.indices) {
      total += abs(((pa[i] shr 16) and 0xFF) - ((pb[i] shr 16) and 0xFF))
      total += abs(((pa[i] shr 8) and 0xFF) - ((pb[i] shr 8) and 0xFF))
      total += abs((pa[i] and 0xFF) - (pb[i] and 0xFF))
    }
    return total.toFloat() / (pa.size * 3f)
  }

  private fun meanLuma(bmp: Bitmap): Float {
    val px = IntArray(bmp.width * bmp.height)
    bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
    var total = 0L
    for (p in px) {
      val r = (p shr 16) and 0xFF
      val g = (p shr 8) and 0xFF
      val b = p and 0xFF
      total += (r * 4 + g * 5 + b * 3) shr 3
    }
    return total.toFloat() / px.size
  }

  private fun decodeFirst(files: List<File>): Bitmap =
    BitmapFactory.decodeFile(files.first().absolutePath)
      ?: throw AssertionError("thumbnail frame does not decode: ${files.first()}")

  /**
   * Decodes up to [count] evenly spaced frames across the rendered loop (poster included) so
   * the pairwise distinctness floor sees the card as it PLAYS, not only at loop phase 0 where
   * every time-driven preset is still at its identity state.
   */
  private fun decodeSampled(files: List<File>, count: Int): List<Bitmap> {
    val indexes = if (files.size <= count) files.indices.toList()
    else (0 until count).map { k ->
      (k.toDouble() * (files.size - 1) / (count - 1).coerceAtLeast(1)).toInt()
    }.distinct()
    return indexes.map { k ->
      BitmapFactory.decodeFile(files[k].absolutePath)
        ?: throw AssertionError("thumbnail frame does not decode: ${files[k]}")
    }
  }

  @Test
  fun everyBodyPresetRendersARealNonBlankDistinctThumbnail() {
    val source = sourceFrame()
    val presets = MasterEffectRegistry.search(MasterEffectCategory.BODY, "")
      .filter { !it.isRouteOnly }
    assertTrue("expected the 10 active Body presets, got ${presets.size}", presets.size == 10)

    val firstFrames = mutableMapOf<String, Bitmap>()
    for (definition in presets) {
      val thumb = EffectThumbnailPipeline.renderThumbnail(context, definition, source)
      assertNotNull(
        "${definition.id} rendered nothing — the gallery would fall back to the reference image",
        thumb,
      )
      val rendered = thumb!!
      assertTrue("thumbnail has no frames for ${definition.id}", rendered.frameFiles.isNotEmpty())

      val frame = decodeFirst(rendered.frameFiles)
      firstFrames[definition.id] = frame

      // 2. The black-card regression: a rendered thumbnail must never be an empty picture.
      val luma = meanLuma(frame)
      assertTrue(
        "${definition.id} thumbnail is blank/black (mean luma=$luma) — the GL composite lost the picture",
        luma > BLANK_MEAN_MAX,
      )

      // 3. The effect was actually drawn on the source frame (not a passthrough).
      val diff = meanDiff(frame, sourceTile(source))
      assertTrue(
        "${definition.id} thumbnail does not differ from the source frame (mean diff=$diff)",
        diff > 0.5f,
      )
      LookVerificationReport.line(
        "${definition.id}: frames=${rendered.frameFiles.size} animated=${rendered.animated} luma=$luma diffVsSource=$diff"
      )
    }

    // 4. No generic image shared across presets: every pair of presets is visually distinct.
    val ids = firstFrames.keys.toList()
    for (i in ids.indices) for (j in i + 1 until ids.size) {
      val d = meanDiff(firstFrames.getValue(ids[i]), firstFrames.getValue(ids[j]))
      LookVerificationReport.line("pairwise ${ids[i]} vs ${ids[j]}: $d")
      assertTrue(
        "${ids[i]} and ${ids[j]} thumbnails are visually identical ($d) — one generic render cannot serve every preset",
        d > PAIRWISE_MIN_MEAN_DIFF,
      )
    }

    // 5. Cache round-trip: the second render comes from disk and must STILL be a real picture
    // (a blank cache entry used to be served forever — the persistent black cards).
    for (definition in presets) {
      val cached = EffectThumbnailPipeline.renderThumbnail(context, definition, source)
      assertNotNull("cached render missing for ${definition.id}", cached)
      val frame = decodeFirst(cached!!.frameFiles)
      assertTrue(
        "${definition.id} cached thumbnail is blank — the cache must self-heal black entries",
        meanLuma(frame) > BLANK_MEAN_MAX,
      )
    }
  }

  /**
   * The Video Effects panel must show the same live rendered cards as the Body Effects panel:
   * every VIDEO preset renders its real GPU post-process look on the source frame. A preset that
   * renders nothing would fall back to a bare icon in the gallery — the exact "video effects
   * don't show live previews" regression the user reported. Animated presets (noise, glitch,
   * flash, spin, ...) are REPORTED (not asserted) so the evidence shows what loops on device.
   */
  @Test
  fun everyVideoPresetRendersARealDistinctThumbnail() {
    val source = sourceFrame()
    val presets = MasterEffectRegistry.search(MasterEffectCategory.VIDEO, "")
      .filter { !it.isRouteOnly }
    assertTrue("expected the 30 active Video presets, got ${presets.size}", presets.size == 30)

    val framesById = mutableMapOf<String, List<Bitmap>>()
    val animatedIds = mutableListOf<String>()
    for (definition in presets) {
      val thumb = EffectThumbnailPipeline.renderThumbnail(context, definition, source)
      assertNotNull(
        "${definition.id} rendered nothing — the Video Effects card falls back to a bare icon",
        thumb,
      )
      val rendered = thumb!!
      assertTrue("thumbnail has no frames for ${definition.id}", rendered.frameFiles.isNotEmpty())
      if (rendered.animated && rendered.frameFiles.size > 1) animatedIds += definition.id

      val frames = decodeSampled(rendered.frameFiles, PAIRWISE_FRAME_SAMPLES)
      framesById[definition.id] = frames
      val frame = frames.first()

      val luma = meanLuma(frame)
      assertTrue(
        "${definition.id} thumbnail is blank/black (mean luma=$luma)",
        luma > BLANK_MEAN_MAX,
      )
      val diff = meanDiff(frame, sourceTile(source))
      LookVerificationReport.line(
        "video ${definition.id}: frames=${rendered.frameFiles.size} animated=${rendered.animated} luma=$luma diffVsSource=$diff"
      )
      assertTrue(
        "${definition.id} thumbnail does not differ from the source frame (mean diff=$diff) — the effect drew nothing visible",
        diff > 0.5f,
      )
    }
    LookVerificationReport.line("video animated presets on device: $animatedIds")

    // Distinctness: colour grades can be subtle, but a 64dp card that cannot tell two presets
    // apart is the "all cards look the same" complaint — keep an honest floor. Time-driven
    // presets are intentionally IDENTITY at loop phase 0 (the spin angle is sin(0)=0, the acid
    // hue shift is neutral, ...), so two different presets can share an exactly identical POSTER
    // frame (measured: video_spin vs video_acid, diff 0.0). The floor therefore compares the
    // WORST aligned frame across the rendered loop, which is what the animated card actually
    // shows while it plays.
    val ids = framesById.keys.toList()
    for (i in ids.indices) for (j in i + 1 until ids.size) {
      val a = framesById.getValue(ids[i])
      val b = framesById.getValue(ids[j])
      val d = (0 until minOf(a.size, b.size)).maxOf { k -> meanDiff(a[k], b[k]) }
      assertTrue(
        "${ids[i]} and ${ids[j]} video thumbnails are visually identical ($d)",
        d > VIDEO_PAIRWISE_MIN_MEAN_DIFF,
      )
    }
  }
}
