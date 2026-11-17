package com.example.engine.ai.cutout

import android.content.Context
import com.example.domain.model.VideoClip
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Orchestration tests for the persistent clip-level cutout.
 *
 * The reported defect was not a maths bug: it was the STATE MACHINE. The effect existed only at one
 * timeline position because a mask was requested, produced and then thrown away by a per-frame
 * validity rule. These tests pin the replacement contract:
 *
 *  - one source picture is segmented ONCE, no matter how many frames / positions ask for it;
 *  - the record stays valid while the clip is extended, trimmed or moved (no timeline position in
 *    the key — the bug);
 *  - changing a background setting reuses the matte, changing a matte setting re-segments;
 *  - a failure is reported honestly and retried a bounded number of times, never in a loop.
 *
 * The two real effects of a job (image decode + ML Kit segmentation) are replaced through
 * [ClipCutoutRunner.jobRunner]; every other line executed here is the production code path.
 */
@RunWith(RobolectricTestRunner::class)
class ClipCutoutRunnerStateTest {

  private lateinit var context: Context
  private lateinit var dir: File
  private val segmentations = AtomicInteger(0)
  // lateinit is forbidden on nullable types; null = "no runner was installed before the test".
  private var originalRunner: ((Context, VideoClip, BgRemoveParams, ClipCutoutRecord, Int, Int) -> ClipCutoutRecord)? = null

  @Before
  fun setUp() {
    context = RuntimeEnvironment.getApplication()
    dir = File(context.filesDir, "clip_cutouts_test_${System.nanoTime()}").apply { mkdirs() }
    ClipCutoutStore.initDirectory(dir)
    ClipCutoutStore.clear()
    ClipCutoutRunner.clear()
    ClipCutoutStore.logger = { }
    segmentations.set(0)
    originalRunner = ClipCutoutRunner.jobRunner
  }

  @After
  fun tearDown() {
    ClipCutoutRunner.jobRunner = originalRunner
    ClipCutoutRunner.clear()
    ClipCutoutStore.logger = { runCatching { android.util.Log.w("ClipCutoutStore", it) }; Unit }
    dir.deleteRecursively()
  }

  private fun clip(
    id: String = "img-1",
    isVideo: Boolean = false,
    durationMs: Long = 10_000L,
    startMs: Long = 0L,
    uri: String = "file:///tmp/photo.jpg",
  ) = VideoClip(
    id = id,
    uri = uri,
    name = "photo.jpg",
    isVideo = isVideo,
    timelineStartMs = startMs,
    durationMs = durationMs,
    sourceStartMs = 0L,
    sourceEndMs = 10_000L,
    width = 1080,
    height = 1920,
    hasAudio = false,
  ).copy(isBackgroundRemoved = true)

  /** A real matte (disc + soft band) written through the REAL store, as the segmenter would. */
  private fun fakeSegmentation(w: Int, h: Int): ByteArray = ByteArray(w * h) { i ->
    val x = i % w
    val y = i / w
    val dx = x - w / 2
    val dy = y - h / 3
    val r = kotlin.math.sqrt((dx * dx + dy * dy).toDouble())
    val edge = minOf(w, h) * 0.3
    when {
      r < edge - 2 -> 255.toByte()
      r > edge + 2 -> 0
      else -> (((edge + 2 - r) / 4.0) * 255).toInt().coerceIn(0, 255).toByte()
    }
  }

  private fun installSegmentation(failure: String? = null) {
    ClipCutoutRunner.jobRunner = { _, c, params, record, aw, ah ->
      // Count every INVOCATION of the segmenter, on both paths. The failure test asserts that the
      // backoff and the attempt cap stop the runner from calling the segmenter again - which only
      // means anything if a failed call is counted. Counting successes only made those assertions
      // expect 1 and observe 0, so the "never hammered" guarantee was never actually verified.
      segmentations.incrementAndGet()
      if (failure != null) {
        record.copy(
          clipId = c.id,
          state = CutoutProcessState.UNAVAILABLE,
          failure = failure,
          attempts = record.attempts + 1,
          processedAtMs = System.currentTimeMillis(),
        )
      } else {
        val alpha = fakeSegmentation(aw, ah)
        val complete = record.copy(
          clipId = c.id,
          analysisWidth = aw,
          analysisHeight = ah,
          sourceSignature = ClipCutoutSignature.source(c, aw, ah, 0),
          paramsSignature = ClipCutoutSignature.params(params),
          engineVersion = ClipCutoutEngine.VERSION,
          state = CutoutProcessState.READY,
        )
        val written = ClipCutoutStore.writeMatteIn(dir, complete, alpha)
        complete.copy(
          byteLength = written,
          magic = ClipCutoutStore.magicOf(ClipCutoutMatte.encode(alpha)),
          attempts = 0,
          failure = null,
          processedAtMs = System.currentTimeMillis(),
        )
      }
    }
  }

  // ------------------------------------------------------------------ one matte for the whole clip

  @Test
  fun theSameMatteIsReusedAtEveryTimelinePosition() {
    installSegmentation()
    val c = clip()
    // A 10 s clip sampled the way a preview / export would sample it: 0 .. 10 s in 1 s steps.
    for (t in 0..10) {
      val positionClip = c.copy() // the evaluator hands a fresh immutable clip per frame
      val record = ClipCutoutRunner.ensureBlocking(context, positionClip, BgRemoveParams(), 216, 384)
      assertNotNull("position ${t}s must have a usable matte", record)
      assertEquals(CutoutProcessState.READY, record!!.state)
    }
    assertEquals("the picture must be segmented exactly once", 1, segmentations.get())
  }

  @Test
  fun extendingTrimmingAndMovingTheClipKeepTheMatte() {
    installSegmentation()
    val original = clip(durationMs = 10_000L)
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, original, BgRemoveParams(), 216, 384))
    // Extend 10 s -> 20 s.
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, original.copy(durationMs = 20_000L), BgRemoveParams(), 216, 384))
    // Trim the beginning away.
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, original.copy(timelineStartMs = 3_000L, durationMs = 4_000L), BgRemoveParams(), 216, 384))
    // Trim the end.
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, original.copy(durationMs = 2_000L), BgRemoveParams(), 216, 384))
    // Move it.
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, original.copy(timelineStartMs = 45_000L), BgRemoveParams(), 216, 384))
    assertEquals("none of these edits changes a single pixel of the source", 1, segmentations.get())
  }

  @Test
  fun aBackgroundSettingReusesTheMatteButAMatteSettingReprocesses() {
    installSegmentation()
    val c = clip()
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, c, BgRemoveParams(), 216, 384))
    assertEquals(1, segmentations.get())

    // What is drawn BEHIND the subject: the stored matte is still valid.
    val recoloured = BgRemoveParams(mode = BgRemoveParams.MODE_COLOR, bgColor = 0xFF00FF00.toInt())
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, c, recoloured, 216, 384))
    val withImage = recoloured.copy(mode = BgRemoveParams.MODE_IMAGE, bgUri = "file:///bg.png", bgFit = BgRemoveParams.FIT_CONTAIN)
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, c, withImage, 216, 384))
    assertEquals("background changes must not re-run the segmenter", 1, segmentations.get())

    // What changes the MASK itself: reprocess, because the stored matte no longer describes the cut.
    val tighter = BgRemoveParams(strength = 0.95f)
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, c, tighter, 216, 384))
    assertEquals("changing the cut must re-segment", 2, segmentations.get())
  }

  @Test
  fun aReplacedPictureIsReprocessed() {
    installSegmentation()
    val c = clip()
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, c, BgRemoveParams(), 216, 384))
    assertEquals(1, segmentations.get())
    val replaced = c.copy(uri = "file:///tmp/another.jpg")
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, replaced, BgRemoveParams(), 216, 384))
    assertEquals("a different picture must get its own matte", 2, segmentations.get())
  }

  @Test
  fun aVideoNeverUsesTheClipLevelPath() {
    installSegmentation()
    val video = clip(isVideo = true)
    // The renderer never asks for a clip-level record for a video (see ClipCutoutEngine.isClipLevel),
    // and the engine reports that decision honestly.
    assertTrue(!ClipCutoutEngine.isClipLevel(video))
  }

  // ------------------------------------------------------------------ failure handling

  @Test
  fun aRealFailureIsReportedAndNotRetriedForever() {
    installSegmentation(failure = "The on-device subject segmenter returned no mask for this image.")
    val c = clip()
    // Attempt 1: the runner publishes the honest failure.
    assertNull(ClipCutoutRunner.ensureBlocking(context, c, BgRemoveParams(), 216, 384))
    val failed = ClipCutoutStore.recordFor(c.id)
    assertNotNull(failed)
    assertEquals(CutoutProcessState.UNAVAILABLE, failed!!.state)
    assertEquals("The on-device subject segmenter returned no mask for this image.", failed.failure)

    // The next immediate request must NOT hammer the segmenter: the backoff is real.
    //
    // This is [ClipCutoutRunner.ensure] - the PREVIEW path. It is the one that backoffs, because
    // it is polled per frame. It starts work asynchronously, so it returns null here either way;
    // what matters is that it does not START another attempt inside the window.
    assertNull(ClipCutoutRunner.ensure(context, c, BgRemoveParams(), 216, 384))
    assertEquals("no second attempt inside the backoff window", 1, segmentations.get())

    // ...and it is bounded: once a clip has failed MAX_ATTEMPTS times it never segments again,
    // on the preview path OR the export path.
    val exhausted = failed.copy(attempts = ClipCutoutRunner.MAX_ATTEMPTS)
    ClipCutoutStore.publish(exhausted)
    assertNull(
      "a clip that has already failed MAX_ATTEMPTS times must not segment again (preview)",
      ClipCutoutRunner.ensure(context, c, BgRemoveParams(), 216, 384),
    )
    assertNull(
      "a clip that has already failed MAX_ATTEMPTS times must not segment again (export)",
      ClipCutoutRunner.ensureBlocking(context, c, BgRemoveParams(), 216, 384),
    )
    // ensure() is async, so give any (incorrect) submitted job a moment to run before asserting.
    Thread.sleep(250)
    assertEquals("the attempt cap was not honoured", 1, segmentations.get())
  }

  @Test
  fun retryReArmsAFailedClip() {
    installSegmentation(failure = "temporarily unavailable")
    val c = clip()
    assertNull(ClipCutoutRunner.ensureBlocking(context, c, BgRemoveParams(), 216, 384))
    val failedRecord = ClipCutoutStore.recordFor(c.id)
    assertNotNull("the failure must be published, not swallowed", failedRecord)
    assertEquals(1, failedRecord!!.attempts)

    // The panel's Retry clears the attempts and the failure so the next request tries again.
    val reset = ClipCutoutRunner.retry(c)
    assertNotNull("Retry must return the re-armed record", reset)
    assertEquals(0, reset!!.attempts)
    assertNull(reset.failure)
    assertEquals(
      "Retry must hand the clip back to the runner, not leave it failed",
      CutoutProcessState.IDLE,
      reset.state,
    )
    // Now the model works: the retry produces a matte.
    installSegmentation()
    assertNotNull(ClipCutoutRunner.ensureBlocking(context, c, BgRemoveParams(), 216, 384))
  }

  @Test
  fun aMissingMatteFileIsRepairedInsteadOfCompositingNothing() {
    installSegmentation()
    val c = clip()
    val first = ClipCutoutRunner.ensureBlocking(context, c, BgRemoveParams(), 216, 384)!!
    assertEquals(1, segmentations.get())
    // The project still says READY, but the file is gone (Android cleared app storage, or a backup
    // restore brought the project without its matte) and every in-memory cache is gone with it.
    val persisted = c.copy(cutoutClip = ClipCutoutCodec.encode(first))
    assertTrue(File(dir, first.matteFileName).delete())
    ClipCutoutRunner.clear()
    ClipCutoutStore.clear()

    // The compositor must notice the record is a lie and re-segment - never draw an unmasked frame
    // and never treat the missing file as "nothing to cut".
    val repaired = ClipCutoutRunner.ensureBlocking(context, persisted, BgRemoveParams(), 216, 384)
    assertNotNull("a lost matte must be regenerated, not silently skipped", repaired)
    assertEquals("exactly one repair", 2, segmentations.get())
    assertTrue("the repaired matte must exist on disk again", File(dir, repaired!!.matteFileName).isFile)
    // And the repaired record is usable without any further work.
    val second = ClipCutoutRunner.ensureBlocking(context, persisted, BgRemoveParams(), 216, 384)
    assertNotNull(second)
    assertEquals("a repaired matte must be reused", 2, segmentations.get())
  }

  @Test
  fun theRecordSurvivesAProcessRestartThroughTheClip() {
    installSegmentation()
    val c = clip()
    val record = ClipCutoutRunner.ensureBlocking(context, c, BgRemoveParams(), 216, 384)!!
    val encoded = ClipCutoutCodec.encode(record)
    assertNotNull(encoded)

    // Simulate: process death (in-memory store and caches gone), project reopened from disk. The
    // matte FILE is untouched - it is app-managed storage, which is exactly what has to carry the
    // result across a reopen.
    ClipCutoutRunner.clear()
    ClipCutoutStore.clear()
    val reopened = c.copy(cutoutClip = encoded)
    val restored = ClipCutoutRunner.ensureBlocking(context, reopened, BgRemoveParams(), 216, 384)
    assertNotNull("a reopened project must find its stored matte", restored)
    assertEquals("no re-segmentation after a reopen", 1, segmentations.get())
  }
}
