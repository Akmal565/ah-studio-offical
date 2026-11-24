package com.example.engine.ai.cutout

import com.example.domain.model.VideoClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The v2 parameter contract: what the panel writes, what the project stores, and what the shader
 * reads. A regression here is either a silent setting loss (project reopen / undo) or a wrong
 * composite (background in front of the subject, wrong fit) - both are user-visible bugs.
 */
class BgRemoveContractTest {

  private fun clip(
    id: String = "c1",
    removed: Boolean = true,
    encoded: String? = null,
    isVideo: Boolean = true,
  ) = VideoClip(
    id = id,
    uri = "content://media/external/video/media/1",
    name = "clip",
    isVideo = isVideo,
    timelineStartMs = 0L,
    durationMs = 5000L,
    sourceStartMs = 0L,
    sourceEndMs = 5000L,
    width = 1080,
    height = 1920,
    hasAudio = false,
  ).let { c -> c.copy(isBackgroundRemoved = removed, bgRemove = encoded) }

  // ------------------------------------------------------------------ codec (persistence)

  @Test
  fun everyFieldSurvivesAnEncodeDecode() {
    val p = BgRemoveParams(
      strength = 0.23f,
      softness = 0.91f,
      expand = -0.42f,
      hair = 0.77f,
      decontaminate = 0.06f,
      mode = BgRemoveParams.MODE_GRADIENT,
      bgColor = 0xFF123456.toInt(),
      bgColor2 = 0xFF654321.toInt(),
      bgUri = "content://media/external/images/media/42?x=1&y=2|odd,name",
      bgFit = BgRemoveParams.FIT_CONTAIN,
      bgScale = 2.37f,
      bgOffsetX = -0.5f,
      bgOffsetY = 0.25f,
      bgRotation = -91.5f,
      bgOpacity = 0.4f,
      blurAmount = 0.8f,
      brush = listOf(
        CutoutBrushStroke(points = listOf(0.1f, 0.2f, 0.3f, 0.4f), radius = 0.05f, erase = false),
        CutoutBrushStroke(points = listOf(0.5f, 0.6f), radius = 0.02f, erase = true),
      ),
      brushHardness = 0.15f,
      brushOpacity = 0.65f,
      method = BgRemoveParams.METHOD_COLOUR,
      keyColor = 0xFF00B140.toInt(),
      keyTolerance = 0.37f,
      keySoftness = 0.82f,
    )
    val encoded = BgRemoveCodec.encode(p)
    assertNotNull(encoded)
    // Exact float round trip: the project must restore the SAME settings, not rounded copies.
    assertEquals(p, BgRemoveCodec.decode(encoded))
  }

  @Test
  fun uriWithSeparatorsAndUnicodeSurvives() {
    val uri = "file:///storage/emulated/0/Pictures/əحbaç ka|r%20ışık.png"
    val p = BgRemoveParams(mode = BgRemoveParams.MODE_IMAGE, bgUri = uri)
    val back = BgRemoveCodec.decode(BgRemoveCodec.encode(p))
    assertEquals(uri, back.bgUri)
    assertEquals(BgRemoveParams.MODE_IMAGE, back.mode)
  }

  @Test
  fun defaultsEncodeToNullAndDecodeBack() {
    assertNull(BgRemoveCodec.encode(BgRemoveParams()))
    assertEquals(BgRemoveParams(), BgRemoveCodec.decode(null))
    assertEquals(BgRemoveParams(), BgRemoveCodec.decode(""))
  }

  @Test
  fun legacyFourFieldProjectsStillLoad() {
    // Written by the previous build: `strength,softness,mode,color`.
    val p = BgRemoveCodec.decode("0.75,0.2,1,-16711936")
    assertEquals(0.75f, p.strength, 0f)
    assertEquals(0.2f, p.softness, 0f)
    assertEquals(BgRemoveParams.MODE_COLOR, p.mode)
    assertEquals(0xFF00FF00.toInt(), p.bgColor)
    // New fields take their defaults instead of corrupting the rest of the look.
    assertEquals(BgRemoveParams().hair, p.hair, 0f)
    assertEquals(BgRemoveParams().bgOpacity, p.bgOpacity, 0f)
  }

  @Test
  fun garbageNeverProducesANaNOrAnIllegalMode() {
    val p = BgRemoveCodec.decode("v2|NaN|oops|99|-1|-1||7|-5|9|9|1e99|-4|-9|-9|-9|abc")
    assertTrue(p.strength.isFinite())
    assertTrue(p.softness.isFinite())
    assertTrue(p.bgScale.isFinite() && p.bgScale >= 0.2f)
    assertTrue(p.bgRotation in -180f..180f)
    assertTrue(p.bgOpacity in 0f..1f)
    assertTrue(p.bgFit in BgRemoveParams.FIT_COVER..BgRemoveParams.FIT_STRETCH)
    assertTrue(p.mode in BgRemoveParams.MODES)
    assertTrue(p.bgOffsetX in -1f..1f && p.bgOffsetY in -1f..1f)
    assertTrue(p.expand in -1f..1f)
  }

  // ------------------------------------------------------- segmentation method / colour key

  @Test
  fun aProjectWrittenBeforeTheMethodStillLoads() {
    // The 19-field v2 form (no method / key fields) is what the previous build wrote.
    val legacy = "v2|0.5|0.35|0|-16777216|-16777216||0|1.0|0.0|0.0|0.0|1.0|0.35|0.0|0.35|0.35||0.4|0.85"
    val p = BgRemoveCodec.decode(legacy)
    assertEquals(BgRemoveParams.METHOD_AUTO, p.method)
    assertEquals(0, p.keyColor)
    assertEquals(BgRemoveParams().keyTolerance, p.keyTolerance, 0f)
    assertEquals(BgRemoveParams().keySoftness, p.keySoftness, 0f)
  }

  @Test
  fun theMethodIsPartOfTheMatteSignatureAndTheBackgroundIsNot() {
    val base = BgRemoveParams()
    val colour = base.copy(method = BgRemoveParams.METHOD_COLOUR, keyColor = 0xFFFFFFFF.toInt())
    assertNotEquals(
      ClipCutoutSignature.params(base),
      ClipCutoutSignature.params(colour)
    )
    assertNotEquals(
      ClipCutoutSignature.params(colour),
      ClipCutoutSignature.params(colour.copy(keyTolerance = 0.9f))
    )
    // The background half must never invalidate a stored matte.
    assertEquals(
      ClipCutoutSignature.params(colour),
      ClipCutoutSignature.params(colour.copy(mode = BgRemoveParams.MODE_COLOR, bgColor = 0xFFFF0000.toInt()))
    )
  }

  @Test
  fun anIllegalMethodFallsBackToAuto() {
    val p = BgRemoveCodec.decode(
      "v2|0.5|0.35|0|-16777216|-16777216||0|1.0|0.0|0.0|0.0|1.0|0.35|0.0|0.35|0.35||0.4|0.85|99|0|0.2|0.3"
    )
    assertEquals(BgRemoveParams.METHOD_AUTO, p.method)
  }

  @Test
  fun usesColorKeyIsTrueOnlyForTheColourMethod() {
    assertTrue(BgRemoveParams(method = BgRemoveParams.METHOD_COLOUR).usesColorKey)
    assertTrue(!BgRemoveParams(method = BgRemoveParams.METHOD_SUBJECT).usesColorKey)
    assertTrue(!BgRemoveParams(method = BgRemoveParams.METHOD_AUTO).usesColorKey)
  }

  @Test
  fun cacheKeyIsStableAndDiscriminating() {
    val a = BgRemoveParams(strength = 0.4f)
    assertEquals(BgRemoveCodec.cacheKey(a), BgRemoveCodec.cacheKey(BgRemoveParams(strength = 0.4f)))
    assertNotEquals(BgRemoveCodec.cacheKey(a), BgRemoveCodec.cacheKey(BgRemoveParams(strength = 0.41f)))
    assertEquals("default", BgRemoveCodec.cacheKey(BgRemoveParams()))
  }

  // ------------------------------------------------------------------ brush (persistence)

  @Test
  fun brushStrokesSurviveAnEncodeDecode() {
    val strokes = listOf(
      CutoutBrushStroke(points = listOf(0.125f, 0.25f, 0.375f, 0.5f), radius = 0.04f, erase = false),
      CutoutBrushStroke(points = listOf(0.75f, 0.875f), radius = 0.0125f, erase = true),
    )
    val p = BgRemoveParams(brush = strokes, brushHardness = 0.7f, brushOpacity = 0.3f)
    val back = BgRemoveCodec.decode(BgRemoveCodec.encode(p))
    assertEquals(strokes, back.brush)
    assertEquals(0.7f, back.brushHardness, 0f)
    assertEquals(0.3f, back.brushOpacity, 0f)
  }

  @Test
  fun aProjectWrittenBeforeTheBrushStillLoads() {
    // The 17-field v2 form (no brush fields at all) is what the previous build wrote.
    val legacy = "v2|0.6|0.2|1|-16711936|-1||0|1.0|0.0|0.0|0.0|1.0|0.35|0.0|0.4|0.2"
    val p = BgRemoveCodec.decode(legacy)
    assertEquals(0.6f, p.strength, 0f)
    assertEquals(BgRemoveParams.MODE_COLOR, p.mode)
    assertEquals(0.2f, p.decontaminate, 0f)
    assertEquals(0, p.brush.size)
    assertEquals(BgRemoveParams().brushHardness, p.brushHardness, 0f)
    assertEquals(BgRemoveParams().brushOpacity, p.brushOpacity, 0f)
  }

  @Test
  fun brushStrokesAreSanitisedAndCapped() {
    val huge = CutoutBrushStroke(
      points = (0..(CutoutBrushStroke.MAX_POINTS + 50)).flatMap { listOf(-0.5f, 2f) },
      radius = 9f,
      erase = false,
    )
    val single = CutoutBrushStroke(points = listOf(0.5f, 0.5f), radius = 0.0001f, erase = true)
    val invalid = CutoutBrushStroke(points = listOf(0.5f), radius = 0.05f)
    val clean = CutoutBrushStroke.sanitize(listOf(huge, single, invalid))
    assertEquals(2, clean.size)
    assertEquals(CutoutBrushStroke.MAX_POINTS * 2, clean[0].points.size)
    assertTrue(clean[0].points.all { it in 0f..1f })
    assertEquals(CutoutBrushStroke.MAX_RADIUS, clean[0].radius, 1e-6f)
    assertEquals(CutoutBrushStroke.MIN_RADIUS, clean[1].radius, 1e-6f)
    assertTrue(clean[1].erase)
    // A decoded stroke list is sanitised too: a corrupted project can never draw outside the frame.
    val decoded = CutoutBrushCodec.decode("b1~r9.0000:-4.0000,7.0000;0.5000,0.5000")
    assertEquals(1, decoded.size)
    assertTrue(decoded[0].points.all { it in 0f..1f })
    assertEquals(CutoutBrushStroke.MAX_RADIUS, decoded[0].radius, 1e-6f)
  }

  @Test
  fun brushCodecRejectsGarbageWithoutThrowing() {
    assertTrue(CutoutBrushCodec.decode(null).isEmpty())
    assertTrue(CutoutBrushCodec.decode("").isEmpty())
    assertTrue(CutoutBrushCodec.decode("b1~").isEmpty())
    assertTrue(CutoutBrushCodec.decode("b1~garbage").isEmpty())
    // A non-finite radius decodes to the default instead of poisoning the texture.
    val nanRadius = CutoutBrushCodec.decode("b1~rNaN:x,y;1,2")
    assertTrue(nanRadius.all { it.radius.isFinite() && it.points.all { p -> p in 0f..1f } })
    assertTrue(CutoutBrushCodec.decode("b1~e0.04:0.5,0.5,0.7").isEmpty())
    assertEquals(null, CutoutBrushCodec.encode(emptyList()))
  }

  @Test
  fun brushSignatureChangesWithEverythingThatAffectsTheTexture() {
    val a = listOf(CutoutBrushStroke(points = listOf(0.1f, 0.1f, 0.2f, 0.2f)))
    assertEquals(
      CutoutBrushCodec.signature(a, 0.4f, 0.8f),
      CutoutBrushCodec.signature(a.map { it.copy() }, 0.4f, 0.8f)
    )
    assertNotEquals(
      CutoutBrushCodec.signature(a, 0.4f, 0.8f),
      CutoutBrushCodec.signature(a, 0.41f, 0.8f)
    )
    assertNotEquals(
      CutoutBrushCodec.signature(a, 0.4f, 0.8f),
      CutoutBrushCodec.signature(a.map { it.copy(radius = 0.05f) }, 0.4f, 0.8f)
    )
  }

  @Test
  fun brushToolArmsOnlyForRestoreOrErase() {
    assertFalse(CutoutBrushTool().isArmed)
    assertTrue(CutoutBrushTool.restore(0.03f).isArmed)
    assertTrue(CutoutBrushTool.erase(0.03f).isArmed)
    assertEquals(CutoutBrushTool.MODE_ERASE, CutoutBrushTool.erase().mode)
    assertEquals(CutoutBrushTool.MODE_RESTORE, CutoutBrushTool.restore().mode)
  }

  // ------------------------------------------------------------------ mode resolution

  @Test
  fun mediaModeWithoutMediaRendersAsTransparent() {
    val p = BgRemoveParams(mode = BgRemoveParams.MODE_IMAGE, bgUri = null)
    assertEquals(BgRemoveParams.MODE_TRANSPARENT, p.effectiveMode())
    val blank = p.copy(bgUri = "   ")
    assertEquals(BgRemoveParams.MODE_TRANSPARENT, blank.effectiveMode())
    val set = p.copy(bgUri = "file:///bg.png")
    assertEquals(BgRemoveParams.MODE_IMAGE, set.effectiveMode())
  }

  @Test
  fun everyModeButTransparentDrawsSomething() {
    BgRemoveParams.MODES.forEach { mode ->
      assertEquals(mode != BgRemoveParams.MODE_TRANSPARENT, BgRemoveParams.replacesBackground(mode))
      assertEquals(
        mode == BgRemoveParams.MODE_IMAGE || mode == BgRemoveParams.MODE_VIDEO,
        BgRemoveParams.needsMedia(mode),
      )
    }
    assertEquals(6, BgRemoveParams.MODES.size)
  }

  // ------------------------------------------------------------------ resolver (media plumbing)

  @Test
  fun resolverOnlyReportsMediaForACutOutClipWithAPicture() {
    assertFalse(BgRemoveResolver.usesMedia(null))
    assertFalse(BgRemoveResolver.usesMedia(BgRemoveParams()))
    assertFalse(BgRemoveResolver.usesMedia(BgRemoveParams(mode = BgRemoveParams.MODE_VIDEO)))
    val img = BgRemoveParams(mode = BgRemoveParams.MODE_IMAGE, bgUri = "file:///bg.png")
    assertTrue(BgRemoveResolver.usesMedia(img))
    assertTrue(BgRemoveResolver.isImageBackground(img))
    assertFalse(BgRemoveResolver.isVideoBackground(img))
    val vid = img.copy(mode = BgRemoveParams.MODE_VIDEO)
    assertTrue(BgRemoveResolver.isVideoBackground(vid))
    assertNull(BgRemoveResolver.backgroundClip(null))
    assertNull(BgRemoveResolver.backgroundClip(BgRemoveParams(mode = BgRemoveParams.MODE_COLOR)))
  }

  @Test
  fun backgroundClipIsAStandInThatTheDecoderPlanCanConsume() {
    val vid = BgRemoveParams(mode = BgRemoveParams.MODE_VIDEO, bgUri = " file:///loop.mp4 ")
    val clip = BgRemoveResolver.backgroundClip(vid)
    assertNotNull(clip)
    assertEquals(BgRemoveResolver.BACKGROUND_CLIP_ID, clip!!.id)
    assertEquals("file:///loop.mp4", clip.uri) // trimmed, never a space-padded URI
    assertTrue(clip.isVideo)
    assertFalse(clip.hasAudio)
    assertTrue(clip.durationMs > 0)
    // Same id for a still picture, but then it is not a video: the image path uploads a texture
    // instead of asking for a decoder.
    val img = BgRemoveResolver.backgroundClip(vid.copy(mode = BgRemoveParams.MODE_IMAGE))
    assertNotNull(img)
    assertFalse(img!!.isVideo)
    assertEquals(BgRemoveResolver.BACKGROUND_CLIP_ID, img.id)
  }

  @Test
  fun backgroundVideoLoopsOverTheClipAndStaysInRange() {
    val vid = BgRemoveParams(mode = BgRemoveParams.MODE_VIDEO, bgUri = "file:///b.mp4")
    assertEquals(0L, BgRemoveResolver.backgroundSourceMs(vid, 0L, 3000L))
    assertEquals(1500L, BgRemoveResolver.backgroundSourceMs(vid, 1500L, 3000L))
    assertEquals(0L, BgRemoveResolver.backgroundSourceMs(vid, 3000L, 3000L))
    assertEquals(500L, BgRemoveResolver.backgroundSourceMs(vid, 9500L, 3000L))
    // Unknown duration / negative playhead must never produce a negative or huge seek.
    assertTrue(BgRemoveResolver.backgroundSourceMs(vid, 12_345L, 0L) >= 0L)
    assertEquals(0L, BgRemoveResolver.backgroundSourceMs(vid, -50L, 1000L))
    // Not a video background -> no decoding at all.
    assertEquals(0L, BgRemoveResolver.backgroundSourceMs(BgRemoveParams(), 500L, 3000L))
  }

  @Test
  fun exportPreloadsEveryReplacementImageAndNothingElse() {
    val params = mapOf(
      "img" to BgRemoveParams(mode = BgRemoveParams.MODE_IMAGE, bgUri = "file:///a.png"),
      "vid" to BgRemoveParams(mode = BgRemoveParams.MODE_VIDEO, bgUri = "file:///b.mp4"),
      "col" to BgRemoveParams(mode = BgRemoveParams.MODE_COLOR, bgColor = -1),
      // Not in the registry: the resolver must fall back to the clip's own encoded params.
      "disk" to null,
    )
    val clips = listOf(
      clip("img"),
      clip("vid"),
      clip("col"),
      clip("disk", encoded = BgRemoveCodec.encode(
        BgRemoveParams(mode = BgRemoveParams.MODE_IMAGE, bgUri = "file:///c.png")
      )),
      clip("off", removed = false, encoded = BgRemoveCodec.encode(
        BgRemoveParams(mode = BgRemoveParams.MODE_IMAGE, bgUri = "file:///never.png")
      )),
    )
    val uris = BgRemoveResolver.imageBackgroundUris(clips) { params[it] }
    assertEquals(listOf("file:///a.png", "file:///c.png"), uris)
    assertTrue(BgRemoveResolver.anyUsesMedia(clips) { params[it] })
    assertFalse(BgRemoveResolver.anyUsesMedia(listOf(clip("col"))) { params[it] })
  }

  // ------------------------------------------------------------------ background geometry

  @Test
  fun fitModesFollowTheSamplingConvention() {
    // The shader samples p = (uv - 0.5) / scale + 0.5, so a SMALLER scale shows more picture.
    // Wide 1920x1080 picture in a 1080x1920 portrait frame (bgAspect 1.78 > vpAspect 0.5625).
    val bgAspect = 1920f / 1080f
    val vpAspect = 1080f / 1920f
    val cover = BgRemoveResolver.fitScales(BgRemoveParams.FIT_COVER, 1920, 1080, 1080, 1920)
    // Height fills the frame, width overflows -> the visible strip keeps the frame's aspect ratio.
    assertEquals(1f, cover[1], 1e-4f)
    assertEquals(bgAspect / vpAspect, cover[0], 1e-4f)
    val contain = BgRemoveResolver.fitScales(BgRemoveParams.FIT_CONTAIN, 1920, 1080, 1080, 1920)
    assertEquals(1f, contain[0], 1e-4f)            // whole width visible
    assertEquals(vpAspect / bgAspect, contain[1], 1e-4f)  // letterbox top/bottom
    // A tall picture in a wide frame mirrors the two axes.
    val tallCover = BgRemoveResolver.fitScales(BgRemoveParams.FIT_COVER, 1080, 1920, 1920, 1080)
    assertEquals(1f, tallCover[0], 1e-4f)
    assertEquals((1920f / 1080f) / (1080f / 1920f), tallCover[1], 1e-4f)
    // The wide picture's visible window must keep the picture's aspect in the frame: with COVER
    // the region shown is narrower than the picture in exactly the frame's aspect ratio.
    val stretch = BgRemoveResolver.fitScales(BgRemoveParams.FIT_STRETCH, 1920, 1080, 1080, 1920)
    assertEquals(1f, stretch[0], 0f)
    assertEquals(1f, stretch[1], 0f)
    // Unknown size -> no fit maths (the video path is already cover-fitted by the compositor).
    val unknown = BgRemoveResolver.fitScales(BgRemoveParams.FIT_COVER, 0, 0, 1080, 1920)
    assertEquals(1f, unknown[0], 0f)
    assertEquals(1f, unknown[1], 0f)
  }

  @Test
  fun zoomDividesTheFitAndIsClamped() {
    val fit = BgRemoveResolver.fitScales(BgRemoveParams.FIT_COVER, 1080, 1080, 1080, 1920)
    val one = BgRemoveResolver.backgroundTransform(
      BgRemoveParams(bgFit = BgRemoveParams.FIT_COVER, bgScale = 1f), 1080, 1080, 1080, 1920
    )
    assertEquals(fit[0], one[0], 1e-5f)
    assertEquals(fit[1], one[1], 1e-5f)
    // Zoom in (scale 2) shows LESS picture -> smaller sampling window.
    val zoomed = BgRemoveResolver.backgroundTransform(
      BgRemoveParams(bgScale = 2f), 1080, 1080, 1080, 1920
    )
    assertEquals(fit[0] / 2f, zoomed[0], 1e-5f)
    assertEquals(fit[1] / 2f, zoomed[1], 1e-5f)
    // Out-of-range input can never make the sampler degenerate.
    val extreme = BgRemoveResolver.backgroundTransform(
      BgRemoveParams(bgScale = 50f, bgOffsetX = 9f, bgRotation = 900f), 1080, 1080, 1080, 1920
    )
    assertTrue(extreme[0] > 0f && extreme[1] > 0f)
    assertEquals(1f, extreme[2], 0f)
    assertEquals(180f, extreme[4], 0f)
  }

  @Test
  fun offsetsAndRotationPassThroughUnchanged() {
    val t = BgRemoveResolver.backgroundTransform(
      BgRemoveParams(bgOffsetX = 0.25f, bgOffsetY = -0.5f, bgRotation = 30f, bgScale = 1f),
      1080, 1080, 1080, 1080,
    )
    assertEquals(0.25f, t[2], 0f)
    assertEquals(-0.5f, t[3], 0f)
    assertEquals(30f, t[4], 0f)
  }

  // ------------------------------------------------------------------ progress plumbing

  @Test
  fun progressReportsRealCountsAndDedupes() {
    SubjectCutoutRegistry.clear()
    SubjectCutoutRegistry.noteWork("clip", 3, 1)
    val first = SubjectCutoutRegistry.progress.value
    assertNotNull(first)
    assertEquals(3, first!!.masksAnalysed)
    assertEquals(1, first.cacheHits)
    assertEquals("clip", first.clipId)
    // Same numbers -> same object (no recomposition storm from a per-frame GL call).
    SubjectCutoutRegistry.noteWork("clip", 3, 1)
    assertTrue(first === SubjectCutoutRegistry.progress.value)
    SubjectCutoutRegistry.noteWork("clip", 4, 1)
    assertEquals(4, SubjectCutoutRegistry.progress.value!!.masksAnalysed)
    SubjectCutoutRegistry.clear()
    assertNull(SubjectCutoutRegistry.progress.value)
    assertEquals(CutoutStatus.IDLE, SubjectCutoutRegistry.status.value)
  }

  @Test
  fun unavailableStatusCarriesTheRealReasonAndRetryClearsIt() {
    SubjectCutoutRegistry.clear()
    SubjectCutoutRegistry.setStatus(CutoutStatus.UNAVAILABLE, "Segmentation model is not downloaded")
    assertEquals("Segmentation model is not downloaded", SubjectCutoutRegistry.statusDetail.value)
    val epochBefore = SubjectCutoutRegistry.epoch
    SubjectCutoutRegistry.retry()
    assertEquals(epochBefore + 1, SubjectCutoutRegistry.epoch)
    assertNull(SubjectCutoutRegistry.statusDetail.value)
    assertEquals(CutoutStatus.IDLE, SubjectCutoutRegistry.status.value)
    // WORKING never carries a stale failure reason.
    SubjectCutoutRegistry.setStatus(CutoutStatus.UNAVAILABLE, "x")
    SubjectCutoutRegistry.setStatus(CutoutStatus.WORKING)
    assertNull(SubjectCutoutRegistry.statusDetail.value)
    SubjectCutoutRegistry.clear()
  }
}
