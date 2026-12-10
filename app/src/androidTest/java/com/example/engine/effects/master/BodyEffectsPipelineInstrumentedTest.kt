package com.example.engine.effects.master

import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.domain.model.AspectRatio
import com.example.domain.model.EffectType
import com.example.domain.model.FrameRate
import com.example.domain.model.Resolution
import com.example.domain.model.Timeline
import com.example.domain.model.VideoClip
import com.example.engine.ai.cutout.SegmentationAvailability
import com.example.engine.ai.cutout.SubjectMaskFrameCache
import com.example.engine.ai.cutout.SubjectMaskWorker
import com.example.engine.effects.master.MasterEffectRegistry
import com.example.engine.composition.gpu.BodyMaskFxStage
import com.example.engine.composition.gpu.BodyPoseCanvasStage
import com.example.engine.composition.gpu.BodyWarpStage
import com.example.engine.composition.gpu.SubjectCutoutStage
import com.example.engine.effects.AndroidTestContextHolder
import com.example.engine.effects.BodyReshapeParams
import com.example.engine.effects.BodyWarpRegistry
import com.example.engine.effects.ClipBodyTracker
import com.example.engine.effects.LookGpuHarness
import com.example.engine.effects.LookVerificationReport
import com.example.engine.export.AsyncFramePipelineEngine
import com.example.engine.export.ExportConfig
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * DEVICE verification of the whole Body Effects pipeline over a REAL person video shipped as an
 * androidTest asset (480x840, 4 s, one standing person, slight zoom motion). This is the test
 * matrix the Body Effects task demands — per stage, with pixels as the evidence:
 *
 *  1. Pose data — the real [ClipBodyTracker] (BlazePose) detects the person.
 *  2. Mask data — the real [SubjectMaskWorker] probe + segmentation produce a person mask.
 *  3. Mask FX render — [SubjectCutoutStage.ensureMask] + [BodyMaskFxStage] change pixels ON the
 *     person (read back through a real GL driver), not anywhere else.
 *  4. Pose warp render — [BodyWarpStage] visibly deforms the frame at the tracked pose.
 *  5. Pose overlay render — [BodyPoseCanvasStage] draws bones from the REAL landmarks.
 *  6. Export parity — committed BODY_FLASH_GLASSING / BODY_STRUCK EffectClips (the ACTIVE
 *     preset catalog) reach the REAL export pipeline (AsyncFramePipelineEngine ->
 *     GpuCompositionRenderer, deterministic masks) and change the exported frame vs the same
 *     timeline without the effect.
 *
 * A stage that silently passes frames through cannot pass here: every assertion is measured from
 * decoded pixels or from real ML output, never from internal flags.
 */
@RunWith(AndroidJUnit4::class)
class BodyEffectsPipelineInstrumentedTest {

  private val context get() = AndroidTestContextHolder.context!!
  private lateinit var dir: File
  private lateinit var personVideo: File

  private companion object {
    /** The test clip's source geometry (app/src/androidTest/assets/person_body.mp4). */
    const val CLIP_W = 480
    const val CLIP_H = 840
    const val CLIP_MS = 4_000L
  }

  @Before
  fun setUp() {
    AndroidTestContextHolder.context = InstrumentationRegistry.getInstrumentation().targetContext
    dir = File(context.cacheDir, "body-effects-${System.nanoTime()}").also { it.mkdirs() }
    personVideo = File(context.cacheDir, "person_body_asset.mp4")
    if (!personVideo.exists() || personVideo.length() == 0L) {
      // androidTest assets are packaged in the TEST APK: read them through the INSTRUMENTATION
      // context, not the target app context (targetContext.assets does not contain
      // person_body.mp4 — a FileNotFoundException here fails every test in the class).
      val instrumentation = InstrumentationRegistry.getInstrumentation()
      instrumentation.context.assets.open("person_body.mp4").use { input ->
        FileOutputStream(personVideo).use { output -> input.copyTo(output) }
      }
    }
    val sizeProbe = personVideo.length()
    check(sizeProbe > 10_000L) { "person test video too small ($sizeProbe bytes) — asset packaging broken" }
    LookVerificationReport.section("Body Effects pipeline (device, real person video)")
    LookVerificationReport.line("stamp=${LookVerificationReport.stamp()} dir=$dir video=${personVideo.length()}B")
  }

  @After
  fun tearDown() {
    runCatching { BodyWarpRegistry.clear() }
    // Cross-test isolation: a matte published for ("person", ~500ms) survived into the next
    // test class and made the warp pass ORDER-DEPENDENTLY instead of on its own merits.
    runCatching { SubjectMaskFrameCache.clear() }
    runCatching { dir.deleteRecursively() }
  }

  // ------------------------------------------------------------------ helpers

  private fun clip(id: String = "person") = VideoClip(
    id = id,
    uri = android.net.Uri.fromFile(personVideo).toString(),
    name = personVideo.name,
    timelineStartMs = 0L,
    durationMs = CLIP_MS,
    sourceStartMs = 0L,
    sourceEndMs = CLIP_MS,
    sourceTotalDurationMs = CLIP_MS,
    width = CLIP_W,
    height = CLIP_H,
    frameRate = 15f,
    hasAudio = false,
  )

  /** Mid-clip frame as a bitmap, upright (the container carries no rotation). */
  private fun frameBitmap(atMs: Long = 500L): Bitmap {
    val r = MediaMetadataRetriever()
    r.setDataSource(personVideo.absolutePath)
    val bmp = r.getFrameAtTime(atMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
      ?: throw AssertionError("no frame at ${atMs}ms in the person test video")
    r.release()
    return bmp
  }

  /** Blocks until the one-shot segmentation probe reports a real verdict (or fails the test). */
  private fun awaitSegmentationVerdict(): SegmentationAvailability {
    SubjectMaskWorker.ensureProbed(context.applicationContext)
    val deadline = System.currentTimeMillis() + 90_000L
    var state = SubjectMaskWorker.availability.value
    while (state is SegmentationAvailability.Checking && System.currentTimeMillis() < deadline) {
      Thread.sleep(500)
      state = SubjectMaskWorker.availability.value
    }
    assertTrue(
      "person segmentation never finished probing: $state",
      state !is SegmentationAvailability.Checking
    )
    return state
  }

  /** Mean |a-b| over RGB, plus the count of strongly changed pixels, for two RGBA byte frames. */
  private fun frameDiff(a: ByteArray, b: ByteArray): Pair<Double, Int> {
    check(a.size == b.size)
    var sum = 0.0
    var changed = 0
    val pixels = a.size / 4
    for (p in 0 until pixels) {
      val o = p * 4
      val d = (abs((a[o].toInt() and 0xFF) - (b[o].toInt() and 0xFF)) +
        abs((a[o + 1].toInt() and 0xFF) - (b[o + 1].toInt() and 0xFF)) +
        abs((a[o + 2].toInt() and 0xFF) - (b[o + 2].toInt() and 0xFF)))
      sum += d
      if (d > 60) changed++
    }
    return sum / pixels to changed
  }

  /** RGBA bytes of [bitmap] in GL row order (bottom-up), alpha forced opaque on readback. */
  private fun rgba(bitmap: Bitmap): ByteArray {
    val w = bitmap.width
    val h = bitmap.height
    val px = IntArray(w * h)
    bitmap.getPixels(px, 0, w, 0, 0, w, h)
    val out = ByteArray(w * h * 4)
    for (y in 0 until h) {
      val srcRow = (h - 1 - y) * w
      for (x in 0 until w) {
        val p = px[srcRow + x]
        val o = (y * w + x) * 4
        out[o] = (p shr 16 and 0xFF).toByte()
        out[o + 1] = (p shr 8 and 0xFF).toByte()
        out[o + 2] = (p and 0xFF).toByte()
        out[o + 3] = 0xFF.toByte()
      }
    }
    return out
  }

  private fun identityPlacement(w: Int, h: Int) =
    com.ahstudio.face.deformation.FaceWarpMapper.Placement.forClip(
      viewportWidth = w, viewportHeight = h,
      rawWidth = w, rawHeight = h,
      naturalRotation = 0, userRotation = 0,
      flipHorizontal = false, flipVertical = false,
      cropScale = 1f, cropOffsetX = 0f, cropOffsetY = 0f,
    )

  // ------------------------------------------------------------------ 1. pose data

  @Test
  fun poseTrackingDetectsThePerson() {
    val tracker = ClipBodyTracker(context.applicationContext, uriFor = { personVideo.absolutePath })
    val pose = tracker.poseAt("person", 500_000L, blocking = true)
    LookVerificationReport.line("poseAt(500ms) -> ${pose != null} confidence=${pose?.confidence}")
    assertTrue("the real BlazePose tracker found no pose at 500 ms", pose != null)
    assertTrue(
      "pose confidence ${pose?.confidence} below the 0.35 warp gate",
      pose!!.confidence >= 0.35f
    )
    assertTrue("no shoulder detected — the standing person must yield torso landmarks", pose.leftShoulder != null || pose.rightShoulder != null)
    assertTrue("no hip detected — the standing person must yield torso landmarks", pose.leftHip != null || pose.rightHip != null)
    tracker.shutdown()
  }

  // ------------------------------------------------------------------ 2. mask data

  @Test
  fun personSegmentationProducesAMask() {
    val state = awaitSegmentationVerdict()
    LookVerificationReport.line("segmentation verdict: $state")
    assertTrue("person segmentation unavailable: $state", state is SegmentationAvailability.Available)

    val bmp = frameBitmap(500L)
    val mask = SubjectMaskWorker.segmentTopDown(bmp)
    assertTrue("segmentTopDown returned no mask for the person frame", mask != null)
    val w = bmp.width
    val h = bmp.height
    check(mask!!.size >= w * h)
    var covered = 0
    for (i in 0 until w * h) if ((mask[i].toInt() and 0xFF) > 128) covered++
    val fraction = covered.toFloat() / (w * h)
    LookVerificationReport.line("mask coverage of the person frame: ${"%.3f".format(fraction)}")
    // One standing person on a plain background: the foreground must be a plausible minority.
    assertTrue("mask covers only ${"%.3f".format(fraction)} of the frame — no real person mask", fraction > 0.03f)
    assertTrue("mask covers ${"%.3f".format(fraction)} of the frame — not a person silhouette", fraction < 0.85f)
  }

  // ------------------------------------------------------------------ 3. mask FX render (GL)

  @Test
  fun bodyMaskFxStageChangesPixelsInsideThePersonRegion() {
    val state = awaitSegmentationVerdict()
    assertTrue("person segmentation unavailable: $state", state is SegmentationAvailability.Available)

    val w = 240
    val h = 420
    val scaled = Bitmap.createScaledBitmap(frameBitmap(500L), w, h, true)
    val harness = LookGpuHarness(size = 64) // bootstrap EGL context; the stages build their own targets
    try {
      harness.bindFbo()
      val realTex = uploadRgba(harness, rgba(scaled), w, h)
      val maskStage = SubjectCutoutStage()
      val stage = BodyMaskFxStage()

      val frameKeyUs = 500_000L
      val ensured = maskStage.ensureMask(
        clipId = "person", srcTex = realTex, analysisAspect = w.toFloat() / h,
        analysisRotation = 0, frameKeyUs = frameKeyUs, blocking = true
      )
      LookVerificationReport.line("ensureMask(blocking) -> $ensured")
      assertTrue("SubjectCutoutStage produced no mask for the person frame", ensured)
      val maskTex = maskStage.latestMaskTexture("person")
      assertTrue("mask texture missing after ensureMask", maskTex > 0)

      // Zero strength must be an exact identity for every mode, including glass and burn.
      for (mode in BodyMaskMode.values()) {
        val zero = stage.apply(
          clipId = "person", params = BodyMaskFxStage.Params(mode, 0xFFE0F2FEL, 0f),
          srcTex = realTex, width = w, height = h, maskStage = maskStage,
          frameKeyUs = frameKeyUs, blocking = true,
        )
        assertTrue("$mode at zero strength must return the unprocessed texture", zero == realTex)
      }

      // Baseline = the same frame drawn WITHOUT the effect (true pass-through), so the diff
      // measures the effect itself and not an uninitialized framebuffer.
      drawTextureToFbo(harness, realTex, w, h)
      val baseline = readFbo(harness, w, h)
      val outTex = stage.apply(
        clipId = "person",
        params = BodyMaskFxStage.Params(BodyMaskMode.FLASH_GLASSING, 0xFFE0F2FEL, 0.9f),
        srcTex = realTex, width = w, height = h,
        maskStage = maskStage, frameKeyUs = frameKeyUs, blocking = true,
      )
      assertTrue("BodyMaskFxStage passed the frame through with a mask available", outTex > 0 && outTex != realTex)
      drawTextureToFbo(harness, outTex, w, h)
      val withEffect = readFbo(harness, w, h)

      val (mean, changed) = frameDiff(baseline, withEffect)
      LookVerificationReport.line("mask FX diff: mean=$mean changed=$changed px")
      assertTrue(
        "flash glassing over the person changed the frame by mean=$mean / $changed px — invisible",
        mean > 4.0 && changed > 400
      )
      stage.release(); maskStage.release()
    } finally {
      harness.close()
    }
  }

  // ------------------------------------------------------------------ 3b. background removal (GL)

  /**
   * The real Remove Background composite, measured in pixels: the extracted subject must stay
   * exactly as it was while everything else becomes the chosen background colour.
   *
   * This is the regression that matters for the reported bugs ("the background comes back", "the
   * original media is shown", "the effect is only a UI colour"): a stage that passes the frame
   * through, or that replaces the WHOLE frame, fails here on the corner or on the centre.
   */
  @Test
  fun backgroundRemovalPutsTheChosenColourBehindTheSubject() {
    val state = awaitSegmentationVerdict()
    assertTrue("person segmentation unavailable: $state", state is SegmentationAvailability.Available)

    val w = 240
    val h = 420
    val scaled = Bitmap.createScaledBitmap(frameBitmap(500L), w, h, true)
    val harness = LookGpuHarness(size = 64)
    try {
      harness.bindFbo()
      val srcTex = uploadRgba(harness, rgba(scaled), w, h)
      val stage = SubjectCutoutStage()
      com.example.engine.ai.cutout.SubjectCutoutRegistry.clear()
      val frameKeyUs = 500_000L
      val red = 0xFFFF0000.toInt()

      val outTex = stage.apply(
        clipId = "cut-colour",
        params = com.example.engine.ai.cutout.BgRemoveParams(
          strength = 0.5f,
          softness = 0.35f,
          mode = com.example.engine.ai.cutout.BgRemoveParams.MODE_COLOR,
          bgColor = red,
        ),
        srcTex = srcTex, width = w, height = h,
        analysisAspect = w.toFloat() / h, analysisRotation = 0,
        frameKeyUs = frameKeyUs, blocking = true, isBaseLayer = true,
      )
      assertTrue(
        "SubjectCutoutStage passed the frame through: no background was composited",
        outTex > 0 && outTex != srcTex
      )
      drawTextureToFbo(harness, outTex, w, h)
      val cut = readFbo(harness, w, h)
      drawTextureToFbo(harness, srcTex, w, h)
      val original = readFbo(harness, w, h)

      // 1. The corners are the new background: red, opaque.
      var corners = 0
      var redCorners = 0
      for (y in 0 until 20) {
        for (x in 0 until 20) {
          for (row in intArrayOf(y, h - 1 - y)) {
            val o = (row * w + x) * 4
            val oRight = (row * w + (w - 1 - x)) * 4
            for (idx in intArrayOf(o, oRight)) {
              corners++
              val r = cut[idx].toInt() and 0xFF
              val g = cut[idx + 1].toInt() and 0xFF
              val b = cut[idx + 2].toInt() and 0xFF
              val a = cut[idx + 3].toInt() and 0xFF
              if (r > 200 && g < 70 && b < 70 && a > 200) redCorners++
            }
          }
        }
      }
      val redFraction = redCorners.toDouble() / corners.coerceAtLeast(1)
      LookVerificationReport.line("background corners painted red: $redCorners / $corners")
      assertTrue(
        "the replacement background only covers ${(redFraction * 100).toInt()}% of the frame corners",
        redFraction > 0.9
      )

      // 2. The subject is untouched: the centre column (where this clip's person stands) must
      //    match the source frame far more closely than the corners do.
      var centreDiff = 0.0
      var centreCount = 0
      for (y in h / 4 until 3 * h / 4) {
        for (x in (w * 45 / 100) until (w * 55 / 100)) {
          val o = (y * w + x) * 4
          for (c in 0 until 3) {
            centreDiff += abs((cut[o + c].toInt() and 0xFF) - (original[o + c].toInt() and 0xFF))
          }
          centreCount += 3
        }
      }
      val centreMean = centreDiff / centreCount.coerceAtLeast(1)
      var cornerDelta = 0.0
      var cornerCount = 0
      for (y in 0 until 20) {
        for (x in 0 until 20) {
          val o = (y * w + x) * 4
          for (c in 0 until 3) {
            cornerDelta += abs((cut[o + c].toInt() and 0xFF) - (original[o + c].toInt() and 0xFF))
          }
          cornerCount += 3
        }
      }
      val cornerMean = cornerDelta / cornerCount.coerceAtLeast(1)
      LookVerificationReport.line("cutout: centre delta=$centreMean corner delta=$cornerMean")
      assertTrue(
        "the subject was modified (centre delta $centreMean >= corner delta $cornerMean)",
        centreMean < cornerMean / 2.0
      )
      assertTrue("the background was not replaced (corner delta $cornerMean)", cornerMean > 30.0)
      stage.release()
    } finally {
      harness.close()
    }
  }

  /**
   * Transparent mode must leave the frame's background fully transparent, and the base layer must
   * write PREMULTIPLIED colour there - otherwise the track below shows as a black hole (the
   * "transparent background renders black" bug) or as a bright fringe (un-premultiplied).
   */
  @Test
  fun transparentModeWritesPremultipliedBackground() {
    val state = awaitSegmentationVerdict()
    assertTrue("person segmentation unavailable: $state", state is SegmentationAvailability.Available)

    val w = 240
    val h = 420
    val scaled = Bitmap.createScaledBitmap(frameBitmap(500L), w, h, true)
    val harness = LookGpuHarness(size = 64)
    try {
      harness.bindFbo()
      val srcTex = uploadRgba(harness, rgba(scaled), w, h)
      val stage = SubjectCutoutStage()
      com.example.engine.ai.cutout.SubjectCutoutRegistry.clear()
      val params = com.example.engine.ai.cutout.BgRemoveParams(
        mode = com.example.engine.ai.cutout.BgRemoveParams.MODE_TRANSPARENT,
      )
      val outTex = stage.apply(
        clipId = "cut-transparent",
        params = params,
        srcTex = srcTex, width = w, height = h,
        analysisAspect = w.toFloat() / h, analysisRotation = 0,
        frameKeyUs = 500_000L, blocking = true, isBaseLayer = true,
      )
      assertTrue("transparent mode passed the frame through", outTex > 0 && outTex != srcTex)
      drawTextureToFbo(harness, outTex, w, h)
      val cut = readFbo(harness, w, h)

      var transparent = 0
      var premultiplied = 0
      var sampled = 0
      for (y in 0 until 20) {
        for (x in 0 until w step 4) {
          val o = (y * w + x) * 4
          val r = cut[o].toInt() and 0xFF
          val g = cut[o + 1].toInt() and 0xFF
          val b = cut[o + 2].toInt() and 0xFF
          val a = cut[o + 3].toInt() and 0xFF
          sampled++
          if (a < 8) transparent++
          if (r < 8 && g < 8 && b < 8) premultiplied++
        }
      }
      LookVerificationReport.line("transparent background pixels: $transparent / $sampled alpha<8")
      assertTrue(
        "transparent mode left only ${transparent}/${sampled} background pixels transparent",
        transparent.toDouble() / sampled.coerceAtLeast(1) > 0.9
      )
      assertTrue(
        "the base layer did not premultiply its background pixels (colour survives alpha 0)",
        premultiplied.toDouble() / sampled.coerceAtLeast(1) > 0.9
      )
      stage.release()
    } finally {
      harness.close()
    }
  }

  // ------------------------------------------------------------------ 4. pose warp render (GL)

  @Test
  fun bodyWarpStageDeformsPixelsAtTheTrackedPose() {
    val w = 240
    val h = 420
    val scaled = Bitmap.createScaledBitmap(frameBitmap(500L), w, h, true)
    val pixels = rgba(scaled)

    val tracker = ClipBodyTracker(context.applicationContext, uriFor = { personVideo.absolutePath })
    BodyWarpRegistry.poseSource = tracker
    BodyWarpRegistry.update(mapOf("person" to BodyReshapeParams(reshape = 0.6f, waist = 0.6f, shoulders = 0.5f)))
    BodyWarpRegistry.updateDraft("person", BodyReshapeParams(reshape = 0.6f, waist = 0.6f, shoulders = 0.5f))

    val harness = LookGpuHarness(size = 64)
    try {
      harness.bindFbo()
      val realTex = uploadRgba(harness, pixels, w, h)
      // Production order (GpuCompositionRenderer.apply): the compositor pre-ensures the person
      // matte through SubjectCutoutStage BEFORE BodyWarpStage runs, and the stage consumes it
      // from SubjectMaskFrameCache. Prime it exactly the same way — the warp hard-requires a
      // real nearby matte (a geometric warp may never guess from pose alone), so a warp test
      // without a matte tests nothing but the honest pass-through.
      val cutout = SubjectCutoutStage()
      val maskReady = cutout.ensureMask(
        clipId = "person", srcTex = realTex, analysisAspect = w.toFloat() / h,
        analysisRotation = 0, frameKeyUs = 500_000L, blocking = true
      )
      LookVerificationReport.line(
        "warp test ensureMask(blocking) -> $maskReady (lastFailure=${SubjectMaskWorker.lastFailure})"
      )
      assertTrue(
        "SubjectCutoutStage produced no matte for the warp (lastFailure=${SubjectMaskWorker.lastFailure})",
        maskReady
      )
      val stage = BodyWarpStage()
      val warpTex = stage.apply(
        clip = clip(), timelinePosMs = 500L, srcTex = realTex,
        width = w, height = h, blocking = true,
        transform = null,
        placementOverride = identityPlacement(w, h),
      )
      LookVerificationReport.line("BodyWarpStage.apply -> ${warpTex > 0 && warpTex != realTex}")
      assertTrue("the warp passed the frame through although a pose exists", warpTex > 0 && warpTex != realTex)
      // Baseline = the same frame drawn WITHOUT the warp.
      drawTextureToFbo(harness, realTex, w, h)
      val baseline = readFbo(harness, w, h)
      drawTextureToFbo(harness, warpTex, w, h)
      val warped = readFbo(harness, w, h)

      val (mean, changed) = frameDiff(baseline, warped)
      LookVerificationReport.line("warp diff: mean=$mean changed=$changed px")
      assertTrue(
        "full reshape warp changed the frame by mean=$mean / $changed px — invisible",
        mean > 1.0 && changed > 60
      )
      stage.release()
      cutout.release()
    } finally {
      harness.close()
      runCatching { tracker.shutdown() }
    }
  }

  // ------------------------------------------------------------------ 5. pose overlay (canvas)

  @Test
  fun bodyPoseCanvasStageDrawsTheRealSkeleton() {
    val tracker = ClipBodyTracker(context.applicationContext, uriFor = { personVideo.absolutePath })
    val pose = tracker.poseAt("person", 500_000L, blocking = true)
    tracker.shutdown()
    assertTrue("no pose for the canvas overlay", pose != null && pose!!.confidence >= 0.35f)

    val w = 240
    val h = 420
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val stage = BodyPoseCanvasStage()
    stage.render(
      canvas,
      listOf(
        BodyPoseCanvasStage.Draw(
          kind = BodyPoseOverlayKind.SKELETON,
          colorArgb = 0xFFFFFFFF,
          intensity = 0.9f,
          pose = pose!!,
          history = emptyList(),
          nowUs = 500_000L,
          placement = identityPlacement(w, h),
          confidenceGate = 0.35f,
        )
      ),
      w, h
    )

    val px = IntArray(w * h)
    bmp.getPixels(px, 0, w, 0, 0, w, h)
    val drawn = px.count { (it and 0x00FFFFFF) != 0 }
    LookVerificationReport.line("skeleton pixels drawn: $drawn")
    assertTrue("the skeleton drew $drawn px from a real pose — nothing rendered", drawn > 300)
  }

  /** The ACTIVE Struck preset draws its burst from the real tracked torso anchor. */
  @Test
  fun bodyPoseCanvasStageDrawsTheStruckBurst() {
    val tracker = ClipBodyTracker(context.applicationContext, uriFor = { personVideo.absolutePath })
    val pose = tracker.poseAt("person", 500_000L, blocking = true)
    tracker.shutdown()
    assertTrue("no pose for the struck overlay", pose != null && pose!!.confidence >= 0.35f)

    val w = 240
    val h = 420
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val stage = BodyPoseCanvasStage()
    stage.render(
      canvas,
      listOf(
        BodyPoseCanvasStage.Draw(
          kind = BodyPoseOverlayKind.STRUCK,
          colorArgb = 0xFFFDE047,
          intensity = 0.9f,
          pose = pose!!,
          history = emptyList(),
          nowUs = 1_050_000L, // mid-cycle so ring + speed lines + flash are all live
          placement = identityPlacement(w, h),
          confidenceGate = 0.35f,
        )
      ),
      w, h
    )

    val px = IntArray(w * h)
    bmp.getPixels(px, 0, w, 0, 0, w, h)
    val drawn = px.count { (it and 0x00FFFFFF) != 0 }
    LookVerificationReport.line("struck pixels drawn: $drawn")
    assertTrue("the struck burst drew $drawn px from a real pose — nothing rendered", drawn > 300)
  }

  // ------------------------------------------------------------------ 6. export parity (full pipeline)

  @Test
  fun committedBodyFlashGlassingChangesTheExportedFrame() {
    exportChangesTheOutput(
      effect = { EffectType.BODY_FLASH_GLASSING to 0xFFE0F2FEL },
      label = "glassing",
      minMeanDiff = 3.0,
      minChangedPx = 400,
    )
  }

  @Test
  fun committedBodyStruckChangesTheExportedFrame() {
    exportChangesTheOutput(
      effect = { EffectType.BODY_STRUCK to 0xFFFDE047L },
      label = "struck",
      minMeanDiff = 0.4,
      minChangedPx = 80,
    )
  }

  private fun exportChangesTheOutput(
    effect: () -> Pair<EffectType, Long>,
    label: String,
    minMeanDiff: Double,
    minChangedPx: Int,
  ) {
    val config = ExportConfig(resolution = Resolution.RES_480P, frameRate = FrameRate.FPS_30)
    val outSize = 240 to 420

    fun export(name: String, withEffect: Boolean): File {
      val clip = clip()
      val timeline = if (withEffect) {
        val (type, color) = effect()
        Timeline(
          aspectRatio = AspectRatio.RATIO_9_16,
          videoClips = listOf(clip),
          effectClips = listOf(
            com.example.domain.model.EffectClip(
              effectType = type,
              timelineStartMs = 0L,
              durationMs = CLIP_MS,
              intensity = 0.9f,
              customName = type.displayName,
              targetClipId = clip.id,
              trackIndex = 1,
              colorArgb = color,
            )
          )
        )
      } else {
        Timeline(aspectRatio = AspectRatio.RATIO_9_16, videoClips = listOf(clip))
      }
      val out = File(dir, "$name.mp4")
      runBlocking { AsyncFramePipelineEngine(context).export(timeline, config, out, sizeOverride = outSize) }
      return out
    }

    // Warm the ML models BEFORE exporting so the deterministic export path finds verified clients.
    val state = awaitSegmentationVerdict()
    LookVerificationReport.line("export test segmentation: $state")
    // A mask-driven effect is an exact identity when its matte is missing (shader mixes with
    // m=0), so an unavailable segmenter produced two byte-identical exports and the assertion
    // below blamed the pipeline for an environment failure. Name the real cause instead.
    val effectType = effect().first
    if (MasterEffectRegistry.maskModeForType(effectType) != null) {
      assertTrue(
        "export [$label] needs person segmentation; probe says $state " +
          "(lastFailure=${SubjectMaskWorker.lastFailure})",
        state is SegmentationAvailability.Available
      )
    }
    if (label == "struck") {
      // Pose data for the overlay: one blocking detection proves the model works on this device.
      val probe = ClipBodyTracker(context.applicationContext, uriFor = { personVideo.absolutePath })
      val pose = probe.poseAt("person", 500_000L, blocking = true)
      probe.shutdown()
      LookVerificationReport.line("export test pose: ${pose != null} conf=${pose?.confidence}")
      assertTrue("no pose for the struck export", pose != null && pose!!.confidence >= 0.35f)
      // The export pipeline resolves poses through BodyWarpRegistry.poseSource (the same source
      // the preview uses). The exporter's prewarm path needs a live source registered.
      BodyWarpRegistry.poseSource = ClipBodyTracker(context.applicationContext, uriFor = { personVideo.absolutePath })
    }

    val baselineFile = export("body-export-$label-baseline", withEffect = false)
    val effectFile = export("body-export-$label-effect", withEffect = true)

    val baseline = decodeFirstFrame(baselineFile, outSize)
    val withEffect = decodeFirstFrame(effectFile, outSize)
    val (mean, changed) = frameDiff(baseline, withEffect)
    LookVerificationReport.line("export [$label] diff: mean=$mean changed=$changed px")
    assertTrue(
      "committed $label body effect did not visibly change the export (mean=$mean, changed=$changed)",
      mean > minMeanDiff && changed > minChangedPx
    )
  }

  private fun decodeFirstFrame(file: File, size: Pair<Int, Int>): ByteArray {
    val r = MediaMetadataRetriever()
    r.setDataSource(file.absolutePath)
    val bmp = r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST)
      ?: throw AssertionError("exported ${file.name} has no decodable frame")
    r.release()
    val scaled = Bitmap.createScaledBitmap(bmp, size.first, size.second, true)
    return rgba(scaled)
  }

  // ------------------------------------------------------------------ GL plumbing

  /** Uploads [pixels] (RGBA, bottom-up rows) as a [w]x[h] texture on the harness' EGL context. */
  private fun uploadRgba(harness: LookGpuHarness, pixels: ByteArray, w: Int, h: Int): Int {
    harness.makeCurrent()
    val ids = IntArray(1)
    android.opengl.GLES20.glGenTextures(1, ids, 0)
    android.opengl.GLES20.glBindTexture(android.opengl.GLES20.GL_TEXTURE_2D, ids[0])
    android.opengl.GLES20.glTexParameteri(android.opengl.GLES20.GL_TEXTURE_2D, android.opengl.GLES20.GL_TEXTURE_MIN_FILTER, android.opengl.GLES20.GL_LINEAR)
    android.opengl.GLES20.glTexParameteri(android.opengl.GLES20.GL_TEXTURE_2D, android.opengl.GLES20.GL_TEXTURE_MAG_FILTER, android.opengl.GLES20.GL_LINEAR)
    android.opengl.GLES20.glTexParameteri(android.opengl.GLES20.GL_TEXTURE_2D, android.opengl.GLES20.GL_TEXTURE_WRAP_S, android.opengl.GLES20.GL_CLAMP_TO_EDGE)
    android.opengl.GLES20.glTexParameteri(android.opengl.GLES20.GL_TEXTURE_2D, android.opengl.GLES20.GL_TEXTURE_WRAP_T, android.opengl.GLES20.GL_CLAMP_TO_EDGE)
    val buf = java.nio.ByteBuffer.allocateDirect(pixels.size).order(java.nio.ByteOrder.nativeOrder())
    buf.put(pixels); buf.position(0)
    android.opengl.GLES20.glTexImage2D(
      android.opengl.GLES20.GL_TEXTURE_2D, 0, android.opengl.GLES20.GL_RGBA, w, h, 0,
      android.opengl.GLES20.GL_RGBA, android.opengl.GLES20.GL_UNSIGNED_BYTE, buf
    )
    return ids[0]
  }

  /** Draws [tex] edge-to-edge into the harness FBO at [w]x[h] so it can be read back. */
  private fun drawTextureToFbo(harness: LookGpuHarness, tex: Int, w: Int, h: Int) {
    harness.bindFbo()
    val copyProgram = com.ahstudio.face.gl.GlUtil.createProgram(
      """
      attribute vec2 aPos;
      varying vec2 vUv;
      void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }
      """.trimIndent(),
      """
      precision mediump float;
      varying vec2 vUv;
      uniform sampler2D uTex;
      void main() { gl_FragColor = texture2D(uTex, vUv); }
      """.trimIndent()
    )
    val quad = com.ahstudio.face.gl.FullscreenQuad()
    android.opengl.GLES20.glUseProgram(copyProgram)
    android.opengl.GLES20.glActiveTexture(android.opengl.GLES20.GL_TEXTURE0)
    android.opengl.GLES20.glBindTexture(android.opengl.GLES20.GL_TEXTURE_2D, tex)
    android.opengl.GLES20.glUniform1i(android.opengl.GLES20.glGetUniformLocation(copyProgram, "uTex"), 0)
    quad.draw(android.opengl.GLES20.glGetAttribLocation(copyProgram, "aPos"))
    android.opengl.GLES20.glFinish()
  }

  private fun readFbo(harness: LookGpuHarness, w: Int, h: Int): ByteArray {
    harness.bindFbo()
    val buf = java.nio.ByteBuffer.allocateDirect(w * h * 4).order(java.nio.ByteOrder.nativeOrder())
    buf.position(0)
    android.opengl.GLES20.glReadPixels(0, 0, w, h, android.opengl.GLES20.GL_RGBA, android.opengl.GLES20.GL_UNSIGNED_BYTE, buf)
    val out = ByteArray(w * h * 4)
    buf.rewind(); buf.get(out)
    return out
  }
}
