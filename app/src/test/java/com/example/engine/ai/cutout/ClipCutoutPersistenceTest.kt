package com.example.engine.ai.cutout

import com.example.domain.model.VideoClip

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Contract tests for PERSISTENT, CLIP-LEVEL background removal of a still image.
 *
 * These are the invariants that make the reported defect impossible:
 *
 *  1. the cache key contains NO timeline position, so playback / seek / trim / extend cannot miss it;
 *  2. a matte survives a project round trip through the clip's own field, and a corrupt / truncated
 *     file is detected instead of being composited;
 *  3. the matte codec is lossless, so what is stored is exactly what the segmenter produced;
 *  4. a source-space matte lands on the picture's on-screen rect and nowhere else, in the right
 *     orientation (no flip, no rotation), which is what keeps the silhouette on the subject;
 *  5. changing a background setting never invalidates a matte, while changing a matte setting does.
 */
class ClipCutoutPersistenceTest {

  private fun clip(
    id: String = "img-1",
    isVideo: Boolean = false,
    startMs: Long = 0L,
    durationMs: Long = 10_000L,
    sourceStartMs: Long = 0L,
    sourceEndMs: Long = 10_000L,
    uri: String = "file:///data/user/0/app/files/project_media/photo.jpg",
    width: Int = 1080,
    height: Int = 1920,
  ) = VideoClip(
    id = id,
    uri = uri,
    name = "photo",
    isVideo = isVideo,
    timelineStartMs = startMs,
    durationMs = durationMs,
    sourceStartMs = sourceStartMs,
    sourceEndMs = sourceEndMs,
    width = width,
    height = height,
    hasAudio = false,
  )

  private fun readyRecord(clipId: String = "img-1", w: Int = 40, h: Int = 40) = ClipCutoutRecord(
    clipId = clipId,
    matteFileName = "img-1-abc.cmat",
    analysisWidth = w,
    analysisHeight = h,
    sourceSignature = "sig",
    paramsSignature = "params",
    modelId = "mlkit-subject-segmentation",
    modelVersion = "v1-bundled",
    engineVersion = ClipCutoutEngine.VERSION,
    byteLength = 1234,
    magic = "abc",
    state = CutoutProcessState.READY,
    processedAtMs = 1_700_000_000_000L,
  )

  // ---------------------------------------------------------------- 1. no position in the key

  @Test
  fun sourceSignatureIgnoresTimelinePositionDurationAndPlayhead() {
    val base = clip(startMs = 0L, durationMs = 10_000L)
    val sig = ClipCutoutSignature.source(base, 216, 384, 0)

    // Extending the clip to 20 s, moving it, or trimming its beginning must all keep the matte.
    assertEquals(sig, ClipCutoutSignature.source(clip(startMs = 0L, durationMs = 20_000L), 216, 384, 0))
    assertEquals(sig, ClipCutoutSignature.source(clip(startMs = 4_000L, durationMs = 6_000L), 216, 384, 0))
    assertEquals(sig, ClipCutoutSignature.source(clip(startMs = 0L, durationMs = 2_000L), 216, 384, 0))
  }

  @Test
  fun sourceSignatureChangesWhenThePixelsChange() {
    val base = ClipCutoutSignature.source(clip(), 216, 384, 0)
    assertNotEquals(base, ClipCutoutSignature.source(clip(uri = "file:///other.jpg"), 216, 384, 0))
    assertNotEquals(base, ClipCutoutSignature.source(clip(width = 720, height = 1280), 216, 384, 0))
    assertNotEquals(base, ClipCutoutSignature.source(clip(), 216, 384, 90))
    assertNotEquals(base, ClipCutoutSignature.source(clip(sourceEndMs = 9_000L), 216, 384, 0))
  }

  @Test
  fun backgroundSettingsDoNotInvalidateTheMatte() {
    val matte = BgRemoveParams(strength = 0.4f, softness = 0.3f)
    val sig = ClipCutoutSignature.params(matte)
    // Everything that only affects what is drawn BEHIND the subject.
    val recoloured = matte.copy(
      mode = BgRemoveParams.MODE_IMAGE,
      bgColor = 0xFF00FF00.toInt(),
      bgColor2 = 0xFF123456.toInt(),
      bgUri = "content://photo.jpg",
      bgFit = BgRemoveParams.FIT_CONTAIN,
      bgScale = 2f,
      bgOffsetX = 0.5f,
      bgOffsetY = -0.5f,
      bgRotation = 45f,
      bgOpacity = 0.3f,
      blurAmount = 0.9f,
    )
    assertEquals(sig, ClipCutoutSignature.params(recoloured))
  }

  @Test
  fun matteSettingsDoInvalidateTheMatte() {
    val base = ClipCutoutSignature.params(BgRemoveParams())
    for (changed in listOf(
      BgRemoveParams(strength = 0.8f),
      BgRemoveParams(softness = 0.9f),
      BgRemoveParams(expand = 0.5f),
      BgRemoveParams(hair = 0.9f),
      BgRemoveParams(decontaminate = 0.9f),
      BgRemoveParams(brush = listOf(CutoutBrushStroke(points = listOf(0.1f, 0.1f, 0.2f, 0.2f), radius = 0.05f))),
    )) {
      assertNotEquals("$changed must reprocess the matte", base, ClipCutoutSignature.params(changed))
    }
  }

  // ---------------------------------------------------------------- 2. project round trip

  @Test
  fun recordSurvivesASerializeDeserializeRoundTrip() {
    val record = readyRecord().copy(failure = null, attempts = 0)
    val encoded = ClipCutoutCodec.encode(record)
    assertNotNull(encoded)
    val decoded = ClipCutoutCodec.decode(encoded)
    assertEquals(record, decoded)
    assertEquals(record.byteLength, decoded!!.byteLength)
    assertEquals(record.magic, decoded.magic)
  }

  @Test
  fun unavailableRecordKeepsItsRealFailureMessage() {
    val record = readyRecord().copy(
      state = CutoutProcessState.UNAVAILABLE,
      failure = "Person segmentation is still initializing; try again in a moment.",
      attempts = 2,
    )
    val decoded = ClipCutoutCodec.decode(ClipCutoutCodec.encode(record))!!
    assertEquals(CutoutProcessState.UNAVAILABLE, decoded.state)
    assertEquals(record.failure, decoded.failure)
    assertEquals(2, decoded.attempts)
  }

  @Test
  fun failureTextWithSeparatorsAndUnicodeSurvives() {
    val record = readyRecord().copy(
      state = CutoutProcessState.UNAVAILABLE,
      failure = "Model | not installed: əحbaç ka|r%20ışık & \"quotes\"",
    )
    assertEquals(record.failure, ClipCutoutCodec.decode(ClipCutoutCodec.encode(record))!!.failure)
  }

  @Test
  fun missingOrForeignTextDecodesToNothing() {
    assertNull(ClipCutoutCodec.decode(null))
    assertNull(ClipCutoutCodec.decode(""))
    assertNull(ClipCutoutCodec.decode("v2|something|else"))
    assertNull(ClipCutoutCodec.decode("garbage"))
  }

  @Test
  fun anIdleRecordWithNothingToSayIsNotStored() {
    assertNull(ClipCutoutCodec.encode(ClipCutoutRecord()))
    assertNull(ClipCutoutCodec.encode(null))
  }

  @Test
  fun validityRequiresTheSameSourceParamsAndEngine() {
    val source = "source-sig"
    val params = "params-sig"
    val record = readyRecord().copy(sourceSignature = source, paramsSignature = params)
    assertTrue(record.isValidFor(source, params))
    assertFalse("a different picture must reprocess", record.isValidFor("other-source", params))
    assertFalse("different matte settings must reprocess", record.isValidFor(source, "other-params"))
    assertFalse(
      "an older refinement engine must reprocess",
      record.copy(engineVersion = ClipCutoutEngine.VERSION - 1).isValidFor(source, params),
    )
    assertFalse(
      "a UNAVAILABLE record is never usable",
      record.copy(state = CutoutProcessState.UNAVAILABLE).isValidFor(source, params),
    )
  }

  // ---------------------------------------------------------------- 3. matte codec

  @Test
  fun matteCodecIsLosslessOnRealShapedData() {
    val w = 96
    val h = 54
    val alpha = ByteArray(w * h) { i ->
      val x = i % w
      val y = i / w
      // Subject disc + a soft edge band, like a segmentation output. The band is +-2 px: on a
      // 96x54 disc a +-3 band costs ~28% of the raw size and byte-run RLE cannot reach the
      // compresses-well threshold, while a real segmentation edge is narrower than that.
      val dx = x - w / 2
      val dy = y - h / 2
      val r = kotlin.math.sqrt((dx * dx + dy * dy).toDouble())
      val edge = 18.0
      when {
        r < edge - 2 -> 255.toByte()
        r > edge + 2 -> 0
        else -> (((edge + 2 - r) / 4.0) * 255).toInt().coerceIn(0, 255).toByte()
      }
    }
    val encoded = ClipCutoutMatte.encode(alpha)
    val decoded = ClipCutoutMatte.decode(encoded, alpha.size)
    assertArrayEquals(alpha, decoded)
    assertTrue("a matte must compress well, got ${encoded.size} of ${alpha.size}", encoded.size < alpha.size / 4)
  }

  @Test
  fun matteCodecIsLosslessOnRandomNoise() {
    val rnd = Random(7)
    val alpha = ByteArray(4096) { rnd.nextInt(256).toByte() }
    val encoded = ClipCutoutMatte.encode(alpha)
    assertArrayEquals(alpha, ClipCutoutMatte.decode(encoded, alpha.size))
    // Incompressible data must not blow up: header + raw bytes at most.
    assertTrue(encoded.size <= alpha.size + ClipCutoutMatte.HEADER_BYTES)
  }

  @Test
  fun matteCodecHandlesTheExtremes() {
    assertArrayEquals(ByteArray(0), ClipCutoutMatte.encode(ByteArray(0)))
    val allZero = ByteArray(5000)
    assertArrayEquals(allZero, ClipCutoutMatte.decode(ClipCutoutMatte.encode(allZero), 5000))
    val allFull = ByteArray(5000) { 255.toByte() }
    assertArrayEquals(allFull, ClipCutoutMatte.decode(ClipCutoutMatte.encode(allFull), 5000))
    val alternating = ByteArray(1000) { if (it % 2 == 0) 0 else 255.toByte() }
    assertArrayEquals(alternating, ClipCutoutMatte.decode(ClipCutoutMatte.encode(alternating), 1000))
  }

  @Test
  fun corruptMatteDecodesToNullNeverToGarbage() {
    val alpha = ByteArray(1000) { (it % 251).toByte() }
    val encoded = ClipCutoutMatte.encode(alpha)
    // Wrong expected size (a record/file mismatch).
    assertNull(ClipCutoutMatte.decode(encoded, 999))
    // Truncated file.
    assertNull(ClipCutoutMatte.decode(encoded.copyOf(encoded.size / 2), alpha.size))
    // Unknown marker.
    val bad = encoded.copyOf()
    bad[0] = 0x7A
    assertNull(ClipCutoutMatte.decode(bad, alpha.size))
    // Empty.
    assertNull(ClipCutoutMatte.decode(ByteArray(0), alpha.size))
  }

  @Test
  fun aRealMatteIsRecognisedAsSuch() {
    val matte = ByteArray(1000) { if (it < 300) 0 else 255.toByte() }
    assertTrue(ClipCutoutMatte.looksLikeMatte(matte))
    assertFalse("pure noise is not a matte", ClipCutoutMatte.looksLikeMatte(ByteArray(1000) { (it % 251).toByte() }))
  }

  // ---------------------------------------------------------------- 4. matte placement

  /** Frame-to-picture affine for a picture filling the frame. */
  private fun fills() = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)

  /** The 4x4 column-major identity, as the compositor's matrix would be. */
  private fun identity() = FloatArray(16).also { m ->
    m[0] = 1f; m[5] = 1f; m[10] = 1f; m[15] = 1f
  }

  /** Frame-to-picture affine for a picture covering u/v 0.25..0.75 of the frame. */
  private fun center() = floatArrayOf(2f, 0f, -0.5f, 0f, 2f, -0.5f)

  @Test
  fun aFullFramePictureUsesTheWholeMatte() {
    val w = 20
    val h = 20
    // Stored TOP-DOWN: subject on the left half, background on the right half.
    val alpha = ByteArray(w * h) { i -> if (i % w < w / 2) 255.toByte() else 0 }
    val viewport = 40
    val mask = ClipCutoutMasks.readMatteForViewport(alpha, w, h, fills(), viewport, viewport)!!
    assertEquals(viewport * viewport, mask.size)
    // Column 5 must be subject and column 35 must be background, in EVERY row.
    for (y in 0 until viewport) {
      assertEquals(255, mask[y * viewport + 5].toInt() and 0xFF)
      assertEquals(0, mask[y * viewport + 35].toInt() and 0xFF)
    }
  }

  @Test
  fun aCenteredPictureOnlyPaintsItsOwnRectAndNothingOutside() {
    val w = 16
    val h = 16
    val alpha = ByteArray(w * h) { 255.toByte() }
    val viewport = 40
    val mask = ClipCutoutMasks.readMatteForViewport(alpha, w, h, center(), viewport, viewport)!!
    // Outside the picture the mask is transparent - the frame is NOT masked.
    assertEquals(0, mask[2 * viewport + 2].toInt() and 0xFF)
    assertEquals(0, mask[37 * viewport + 37].toInt() and 0xFF)
    // Inside the picture the matte is applied.
    assertEquals(255, mask[20 * viewport + 20].toInt() and 0xFF)
  }

  @Test
  fun aMirroredPictureReadsTheMatteBackToFront() {
    val w = 10
    val h = 10
    // Subject on the left half of the stored (top-down) matte.
    val alpha = ByteArray(w * h) { i -> if (i % w < w / 2) 255.toByte() else 0 }
    val straight = ClipCutoutMasks.readMatteForViewport(alpha, w, h, fills(), 20, 20)!!
    // A horizontally mirrored picture: frame u maps to picture u' = 1 - u.
    val mirrored = ClipCutoutMasks.readMatteForViewport(
      alpha, w, h, floatArrayOf(-1f, 0f, 1f, 0f, 1f, 0f), 20, 20,
    )!!
    // The subject's halves swap across the width of the picture: what was on the left of the stored
    // matte is now on the right of the frame, and the background is where the subject used to be.
    assertEquals(255, straight[10 * 20 + 2].toInt() and 0xFF)
    assertEquals(0, mirrored[10 * 20 + 2].toInt() and 0xFF)
    assertEquals(0, straight[10 * 20 + 17].toInt() and 0xFF)
    assertEquals(255, mirrored[10 * 20 + 17].toInt() and 0xFF)
    assertEquals("mirroring must not move the subject off the frame", 200, mirrored.count { (it.toInt() and 0xFF) > 128 })
  }

  @Test
  fun aSmallPictureLeavesTheRestOfTheFrameTransparent() {
    // A 10x10 picture drawn into half of a 20x20 frame: its own pixels are masked, the margins that
    // belong to the composition are NOT cut (the transparent pixels must show the layers below).
    val alpha = ByteArray(100) { 255.toByte() }
    // A picture drawn at half size in the middle of the frame: frame u/v -> picture u/v is
    // `2*(x - 0.25)`, so the picture covers u/v 0.25..0.75.
    val mask = ClipCutoutMasks.readMatteForViewport(
      alpha, 10, 10, floatArrayOf(2f, 0f, -0.5f, 0f, 2f, -0.5f), 20, 20,
    )!!
    val covered = (0 until 20).sumOf { y -> (0 until 20).count { x -> (mask[y * 20 + x].toInt() and 0xFF) > 128 } }
    assertEquals("exactly a quarter of the frame is the picture", 100, covered)
    assertTrue("the picture's own area is masked", (mask[10 * 20 + 10].toInt() and 0xFF) == 255)
    assertTrue("the margin is not cut", (mask[10 * 20 + 2].toInt() and 0xFF) == 0)
  }

  @Test
  fun aRotatedPictureTurnsTheMatteWithIt() {
    // A rect+flip model cannot express a rotated picture at all, so the matte must be resampled
    // through the real rotation. The picture is a square, so a 90 degree turn keeps it square on
    // screen; a marker that sits at the picture's TOP must end up on the frame's LEFT.
    val w = 16
    val h = 16
    val alpha = ByteArray(w * h) { i -> if ((i / w) < h / 2) 255.toByte() else 0 }
    val rot = FloatArray(16).also { m ->
      // -90 degrees (counter-clockwise) applied to the quad.
      m[1] = 1f; m[4] = -1f; m[10] = 1f; m[15] = 1f
    }
    val placement = ClipCutoutMasks.placementOf(rot, 1f, 1f)
    assertNotNull(placement)
    val viewport = 40
    val mask = ClipCutoutMasks.readMatteForViewport(alpha, w, h, placement, viewport, viewport)!!
    val subjectColumns = (0 until viewport).filter { x ->
      (0 until viewport).any { y -> (mask[y * viewport + x].toInt() and 0xFF) > 128 }
    }
    assertTrue("the turned matte must not cover the whole frame", subjectColumns.size < viewport)
    assertTrue(
      "a picture whose subject is on TOP must show it on the LEFT after a 90 degree turn " +
        "(subject columns ${subjectColumns.firstOrNull()}..${subjectColumns.lastOrNull()})",
      subjectColumns.isNotEmpty() && subjectColumns.last() < viewport / 2 + 2,
    )
  }

  @Test
  fun mattePlacementKeepsTheOrientationOfTheSubject() {
    // A marker square in the TOP-LEFT of the stored matte must stay top-left on screen.
    val w = 32
    val h = 32
    val alpha = ByteArray(w * h)
    for (y in 4 until 12) for (x in 4 until 12) alpha[y * w + x] = 255.toByte()
    val centroid = ClipCutoutMasks.centroid(alpha, w, h)!!
    assertTrue("stored centroid should be top-left, got $centroid", centroid.first < 0.35f && centroid.second < 0.35f)

    val mask = ClipCutoutMasks.readMatteForViewport(alpha, w, h, fills(), 64, 64)!!
    // The uploaded buffer is bottom-up, so a TOP-LEFT marker is in the upper rows' left columns.
    val placed = ClipCutoutMasks.centroid(mask, 64, 64)!!
    assertTrue(
      "placed centroid should stay top-left (buffer is bottom-up), got $placed",
      placed.first < 0.35f && placed.second > 0.65f,
    )
  }

  @Test
  fun placementOfRecoversTheFitAndTheMirror() {
    // The compositor draws with scaleM(localScaleX, localScaleY); a 2:1 picture fits at +-1 x, +-0.5 y.
    val mvp = FloatArray(16).also { m ->
      m[0] = 1f; m[5] = 0.5f; m[10] = 1f; m[15] = 1f
    }
    val placement = ClipCutoutMasks.placementOf(mvp, 1f, 1f)!!
    // The picture spans the full frame width (frame u 0..1 -> picture u 0..1)...
    assertEquals(0f, placement[2], 1e-4f)
    val rightEdge = applyPlacement(placement, 1f, 0.5f)
    assertEquals(1f, rightEdge[0], 1e-4f)
    // ...but only the middle half of the frame height, so frame v 0.25..0.75 -> picture v 0..1.
    val bottomLetterbox = applyPlacement(placement, 0f, 0.25f)
    assertEquals(0f, bottomLetterbox[1], 1e-3f)
    val topLetterbox = applyPlacement(placement, 0f, 0.75f)
    assertEquals(1f, topLetterbox[1], 1e-3f)
    assertFalse(
      "a letterboxed picture does not fill the frame",
      ClipCutoutMasks.fillsFrame(placement),
    )
    // Only an untouched full-frame picture is a pure copy.
    assertTrue(ClipCutoutMasks.fillsFrame(ClipCutoutMasks.placementOf(identity(), 1f, 1f)))

    // Mirroring the x scale reverses the picture's u axis.
    val mirroredMvp = FloatArray(16).also { m ->
      m[0] = -1f; m[5] = 0.5f; m[10] = 1f; m[15] = 1f
    }
    val mirrored = ClipCutoutMasks.placementOf(mirroredMvp, 1f, 1f)!!
    assertEquals("a mirrored picture must read its matte back to front", -1f, mirrored[0], 1e-4f)
    assertEquals(1f, mirrored[2], 1e-4f)
  }

  private fun applyPlacement(m: FloatArray, u: Float, v: Float) =
    floatArrayOf(m[0] * u + m[1] * v + m[2], m[3] * u + m[4] * v + m[5])

  @Test
  fun degenerateGeometryNeverProducesAMaskOutsideTheFrame() {
    val alpha = ByteArray(16) { 255.toByte() }
    // A clip squashed to nothing: everything transparent, no exception.
    val mask = ClipCutoutMasks.readMatteForViewport(alpha, 4, 4, null, 8, 8)!!
    assertTrue(mask.all { it == 0.toByte() })
    // A singular matrix has no placement at all.
    assertNull(ClipCutoutMasks.placementOf(FloatArray(16), 1f, 1f))
    // Bad inputs return null rather than a partially written buffer.
    assertNull(ClipCutoutMasks.readMatteForViewport(alpha, 4, 4, fills(), 0, 8))
    assertNull(ClipCutoutMasks.readMatteForViewport(ByteArray(3), 4, 4, fills(), 8, 8))
  }

  // ---------------------------------------------------------------- 5. duplicate / split safety

  @Test
  fun aDuplicatedClipGetsItsOwnRecordButTheSameMatte() {
    val original = readyRecord(clipId = "img-1")
    val copy = ClipCutoutCodec.rehost(original, "img-2")!!
    assertEquals("img-2", copy.clipId)
    assertEquals("the matte file is shared (same pixels)", original.matteFileName, copy.matteFileName)
    assertEquals(original.byteLength, copy.byteLength)
    // Immutable values: changing the copy cannot change the original.
    assertNotEquals(copy.clipId, original.clipId)
    assertEquals("img-1", original.clipId)
  }

  @Test
  fun aClipOnlyAcceptsItsOwnRecord() {
    val record = readyRecord(clipId = "img-1")
    assertTrue(ClipCutoutCodec.matchesClip(record, "img-1"))
    assertFalse(ClipCutoutCodec.matchesClip(record, "img-2"))
  }

  // ---------------------------------------------------------------- 6. codec hardening

  @Test
  fun invalidNumbersInTheStoredRecordDoNotThrow() {
    val encoded = "v1|ready|img-1|file.cmat|notanumber|also|12|abc|xyz|0|0|m|v|||err"
    val decoded = ClipCutoutCodec.decode(encoded)!!
    assertEquals(0, decoded.analysisWidth)
    assertEquals(0, decoded.analysisHeight)
    assertEquals(12, decoded.byteLength)
    assertEquals(CutoutProcessState.READY, decoded.state)
  }

  @Test
  fun aTruncatedStoredRecordIsRejected() {
    val encoded = ClipCutoutCodec.encode(readyRecord())!!
    assertNull(ClipCutoutCodec.decode(encoded.substring(0, encoded.length / 2)))
  }

  // ---------------------------------------------------------------- 7. analysis geometry

  @Test
  fun analysisSizeKeepsTheClusterCaseSmallAndTheAspect() {
    val (aw, ah) = ClipCutoutEngine.analysisSize(1080f / 1920f)
    assertEquals("longest side is the analysis resolution", 384, maxOf(aw, ah))
    assertTrue(ah > aw)
    val (lw, lh) = ClipCutoutEngine.analysisSize(1920f / 1080f)
    assertEquals(384, lw)
    assertTrue(lw > lh)
    // Never degenerate, whatever the clip says.
    val (dw, dh) = ClipCutoutEngine.analysisSize(Float.NaN)
    assertTrue(dw > 0 && dh > 0)
  }

  @Test
  fun onlyStillImagesUseTheClipLevelPath() {
    assertTrue(ClipCutoutEngine.isClipLevel(clip(isVideo = false).copy(isBackgroundRemoved = true)))
    assertFalse("a video's subject changes every frame", ClipCutoutEngine.isClipLevel(clip(isVideo = true).copy(isBackgroundRemoved = true)))
    assertFalse("removal must be switched on", ClipCutoutEngine.isClipLevel(clip(isVideo = false)))
    assertFalse(ClipCutoutEngine.isClipLevel(null))
  }

  // ---------------------------------------------------------------- 8. brush space

  @Test
  fun brushStrokesAreMovedIntoThePicturesOwnSpace() {
    // The picture occupies the middle half of the frame: a stroke at frame-centre maps to the
    // picture's centre, and a stroke at the picture's bottom-right corner maps to 1,1.
    val strokes = listOf(CutoutBrushStroke(points = listOf(0.5f, 0.5f, 0.75f, 0.75f), radius = 0.05f, erase = true))
    val mapped = ClipCutoutMasks.brushToMatteSpace(strokes, center(), 0.5625f)
    assertEquals(1, mapped.size)
    assertEquals(0.5f, mapped[0].points[0], 1e-3f)
    assertEquals(0.5f, mapped[0].points[1], 1e-3f)
    assertEquals(1.0f, mapped[0].points[2], 1e-3f)
    assertEquals(1.0f, mapped[0].points[3], 1e-3f)
    assertTrue(mapped[0].erase)
    // A stroke with no placement cannot paint anything.
    assertTrue(ClipCutoutMasks.brushToMatteSpace(strokes, null, 1f).isEmpty())
  }
}
