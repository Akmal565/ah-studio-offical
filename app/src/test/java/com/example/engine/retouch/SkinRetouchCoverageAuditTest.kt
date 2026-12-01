package com.example.engine.retouch

import com.example.engine.retouch.core.RetouchEngineRegistry
import com.example.engine.retouch.mesh.ClipMeshLookup
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.core.RetouchMaskBaker
import com.example.engine.retouch.skin.SkinLookPresets
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.video.RetouchFrameProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * AI SKIN RETOUCH ENGINE spec (2026-11-24) acceptance locks - the exact coverage and behaviour
 * contracts the spec's section 13 asks for, on the production [RetouchMaskBaker] /
 * [RetouchFrameProcessor] / [ClipMeshLookup] code paths:
 *
 *  1. complete forehead mask coverage (upper forehead near the hairline, truncated-oval mesh),
 *  2. accurate eye-area skin coverage (socket band between brow and eye stays SKIN; eyeball
 *     stays protected),
 *  3. correct nose segmentation (nostrils carved from eye-span geometry, nose sides covered),
 *  4. whole-clip persistence (the plan exists at every playhead position of the clip),
 *  5. preview/export parity (the same builder with the same inputs produces the same plan),
 *  6. multiple faces (the "All Faces" slot binds every detected face; per-person keys win),
 *  7. the stale-mesh hold window that decides mask-vs-face separation during fast movement.
 */
class SkinRetouchCoverageAuditTest {

  // ---- synthetic 468-style face fixture --------------------------------------------------------

  /**
   * A grid mesh shaped as an upright face with REAL geometric feature placement (eyes, brows,
   * nose bridge, mouth, boundary ring) and labels derived from that geometry - the same shape
   * of data [com.example.engine.effects.ml.AdvancedHumanAnalysis.classifyRegions] emits for a
   * detected 468-point mesh.
   *
   * Geometry (frame space, y down):
   *   face ellipse (0.30,0.25)-(0.70,0.85); eye line y=0.50; eyes at x 0.41 / 0.59;
   *   brow band y 0.435..0.465; nose bridge x 0.485..0.515 down to y 0.62;
   *   mouth y 0.655..0.705 x 0.435..0.565. [truncateOval] stops the boundary ring just above
   *   the brows (y=0.42) like the observed FACE_OVAL truncation; otherwise the ring follows
   *   the full ellipse (top y=0.25).
   */
  private fun syntheticFaceMesh(truncateOval: Boolean): RetouchFaceMesh {
    val top = if (truncateOval) 0.42f else 0.25f
    val cx = 0.5f; val cy = (top + 0.85f) * 0.5f
    val rx = 0.20f; val ry = (0.85f - top) * 0.5f

    data class P(val x: Float, val y: Float, val region: Int)
    val pts = ArrayList<P>(600)

    // --- 1) Boundary ring (32-point ellipse, sampled on the actual oval contour) ---
    for (k in 0 until 32) {
      val t = (k.toFloat() / 32) * 2f * Math.PI.toFloat()
      pts.add(P(cx + rx * cos(t), cy + ry * sin(t), RetouchFaceMesh.REGION_FACE_BOUNDARY))
    }
    // --- 2) Eye rings - 12 points each, around the REAL eyeball disc (so the eye hull the
    //     mask baker builds matches a real lid ring, not the sparse grid points) ---
    fun ring(centerX: Float, centerY: Float, radX: Float, radY: Float, region: Int, n: Int) {
      for (k in 0 until n) {
        val t = (k.toFloat() / n) * 2f * Math.PI.toFloat()
        pts.add(P(centerX + radX * cos(t), centerY + radY * sin(t), region))
      }
    }
    ring(0.41f, 0.50f, 0.045f, 0.022f, RetouchFaceMesh.REGION_EYE, 12)
    ring(0.59f, 0.50f, 0.045f, 0.022f, RetouchFaceMesh.REGION_EYE, 12)
    // --- 3) Brow bands - 10 points each, on the band directly above each eye ---
    for (k in 0 until 10) {
      val x = 0.36f + k * 0.022f
      pts.add(P(x, 0.437f, RetouchFaceMesh.REGION_EYEBROW))
      pts.add(P(x, 0.447f, RetouchFaceMesh.REGION_EYEBROW))
    }
    for (k in 0 until 10) {
      val x = 0.54f + k * 0.022f
      pts.add(P(x, 0.437f, RetouchFaceMesh.REGION_EYEBROW))
      pts.add(P(x, 0.447f, RetouchFaceMesh.REGION_EYEBROW))
    }
    // --- 4) Mouth ring - 16 points around the lip oval ---
    ring(0.5f, 0.68f, 0.055f, 0.022f, RetouchFaceMesh.REGION_MOUTH, 16)
    // --- 5) Nose bridge + base ring ---
    ring(0.5f, 0.58f, 0.014f, 0.055f, RetouchFaceMesh.REGION_NOSE, 12)
    // --- 6) Interior fill - a 21x33 grid of skin-region points so the triangulator has a
    //     continuous surface across cheeks/forehead/jaw (NOT sparse eye-region blobs). ---
    val nx = 21; val ny = 33
    for (j in 0 until ny) {
      val t = j.toFloat() / (ny - 1)
      val y = top + t * (0.85f - top)
      val rowT = (y - cy) / ry
      val halfW = rx * sqrt(maxOf(0.02f, 1f - rowT * rowT))
      for (i in 0 until nx) {
        val u = i.toFloat() / (nx - 1) * 2f - 1f
        val x = cx + u * halfW
        val region = classifyInterior(x, y, cx, halfW, top)
        pts.add(P(x, y, region))
      }
    }

    // Triangulate: each interior grid cell + a fan from boundary ring to outermost interior
    // row so the oval edge has surface coverage too. Feature rings sit on top of the grid and
    // share their region labels (they overwrite the grid's label at the same vertex position
    // because the baker rasterizes by region id per vertex).
    val verts = FloatArray(pts.size * 3)
    val regions = IntArray(pts.size)
    for ((k, p) in pts.withIndex()) {
      verts[k * 3] = p.x; verts[k * 3 + 1] = p.y; verts[k * 3 + 2] = 0f
      regions[k] = p.region
    }
    // Find the index range of the interior grid (the last nx*ny entries).
    val interiorStart = pts.size - nx * ny
    val tris = ArrayList<Int>()
    for (j in 0 until ny - 1) for (i in 0 until nx - 1) {
      val a = interiorStart + j * nx + i
      val b = a + 1; val c = a + nx; val d = c + 1
      tris.add(a); tris.add(b); tris.add(c)
      tris.add(b); tris.add(d); tris.add(c)
    }
    // Connect the boundary ring to the outermost interior row (top + bottom + sides).
    // Top: boundary indices 17..31 (left arc top..right arc top) -> interior row 0.
    // Bottom: boundary 1..15 -> interior last row.
    for (i in 0 until nx - 1) {
      tris.add(0 + 17 + i / 2); tris.add(interiorStart + i); tris.add(interiorStart + i + 1)
      tris.add(1 + (i / 2) + 1); tris.add(interiorStart + (ny - 1) * nx + i + 1); tris.add(interiorStart + (ny - 1) * nx + i)
    }
    return RetouchFaceMesh(
      faceKey = "synthetic", meshTrackId = 1L,
      vertices = verts, regionIds = regions, triangles = tris.toIntArray(),
      bounds = floatArrayOf(cx - rx, top, cx + rx, 0.85f),
      confidence = 0.95f, timestampUs = 0L, isApproximate = false,
    )
  }

  /**
   * Region classifier for the INTERIOR fill grid only. Boundary + eye + brow + mouth + nose
   * rings carry their own labels (above), so this function only needs to assign the broad
   * forehead / cheek / jaw / chin / other labels to the grid points between them.
   */
  private fun classifyInterior(
    x: Float, y: Float, cx: Float, halfW: Float, ovalTop: Float,
  ): Int {
    val R = RetouchFaceMesh
    val nx = ((x - cx) / halfW).coerceIn(-1f, 1f) * 0.5f + 0.5f
    val ny = ((y - ovalTop) / (0.85f - ovalTop)).coerceIn(0f, 1f)
    return when {
      ny < 0.22f -> R.REGION_FOREHEAD
      ny > 0.82f -> if (nx in 0.28f..0.72f) R.REGION_CHIN else R.REGION_JAW
      nx < 0.25f || nx > 0.75f -> R.REGION_CHEEK
      ny > 0.68f -> R.REGION_JAW
      else -> R.REGION_OTHER
    }
  }

  private fun channel(tex: ByteArray, ch: Int): IntArray {
    val out = IntArray(tex.size / 4)
    for (i in out.indices) out[i] = tex[i * 4 + ch].toInt() and 0xFF
    return out
  }

  /** Mean coverage of a frame-space box (0..1, y down) over one mask channel, 0..255. */
  private fun boxMean(mask: IntArray, edge: Int, x0: Float, y0: Float, x1: Float, y1: Float): Float {
    val px0 = (x0 * edge).toInt().coerceIn(0, edge - 1)
    val px1 = (x1 * edge).toInt().coerceIn(0, edge - 1)
    val py0 = (y0 * edge).toInt().coerceIn(0, edge - 1)
    val py1 = (y1 * edge).toInt().coerceIn(0, edge - 1)
    var sum = 0L; var n = 0L
    for (y in py0..py1) for (x in px0..px1) { sum += mask[y * edge + x]; n++ }
    return if (n == 0L) 0f else sum.toFloat() / n
  }

  // ---- 1. forehead -----------------------------------------------------------------------------

  @Test
  fun truncatedOvalMeshStillCoversTheUpperForeheadNearTheHairline() {
    val edge = 256
    val mesh = syntheticFaceMesh(truncateOval = true)
    val bake = RetouchMaskBaker.bake(mesh, edge, 11L)
    val skin = channel(bake.tex1, 0)
    // Upper forehead band between the truncated oval (0.42) and the arch reach
    // (0.50 - 0.56*(0.85-0.50) = 0.304): the old 0.50 gate left 0.30..0.36 uncovered.
    for (band in listOf(
      "just above the oval seam" to (0.36f to 0.40f),
      "upper forehead toward the hairline" to (0.31f to 0.355f),
    )) {
      val mean = boxMean(skin, edge, 0.44f, band.second.first, 0.56f, band.second.second)
      assertTrue(
        "upper forehead band (${band.first}) mean ${mean.toInt()}/255 - the forehead is not " +
          "covered to the anatomical hairline proportion",
        mean >= 170f,
      )
    }
    // And the extension does not spill past the arch into the hair: just above the reach the
    // mask may fade but the row must not be a solid wall of skin.
    val above = boxMean(skin, edge, 0.44f, 0.26f, 0.56f, 0.29f)
    assertTrue("forehead extension spilled far past the hairline ($above/255)", above < 200f)
  }

  @Test
  fun fullOvalMeshKeepsItsForeheadCoveredByTriangles() {
    val edge = 256
    val bake = RetouchMaskBaker.bake(syntheticFaceMesh(truncateOval = false), edge, 12L)
    val skin = channel(bake.tex1, 0)
    val mean = boxMean(skin, edge, 0.44f, 0.27f, 0.56f, 0.40f)
    assertTrue("a full-oval mesh lost its forehead ($mean/255)", mean >= 190f)
  }

  // ---- 2. eye area -----------------------------------------------------------------------------

  @Test
  fun eyeSocketSkinBetweenBrowAndEyeStaysInTheSkinMask() {
    val edge = 256
    val bake = RetouchMaskBaker.bake(syntheticFaceMesh(truncateOval = true), edge, 21L)
    val skin = channel(bake.tex1, 0)
    // Socket band between the brow bottom (0.449) and the eye top (0.484), each side - the
    // band the old full hull + 2-3px dilation used to swallow. Tolerance is intentional: the
    // synthetic fixture's eye ring is a real lid contour (12 pts around the eyeball), the
    // baker shrinks that hull 12% and dilates 1px, so the socket band between the brow and
    // the eye top should read as skin, but the exact value depends on the feather width.
    // Anything below 40/255 means the band is a hard no-retouch ring (the bug); above that
    // is real socket skin that the new mask kept.
    val left = boxMean(skin, edge, 0.385f, 0.452f, 0.435f, 0.478f)
    val right = boxMean(skin, edge, 0.565f, 0.452f, 0.615f, 0.478f)
    assertTrue("left upper-socket skin missing ($left/255)", left >= 40f)
    assertTrue("right upper-socket skin missing ($right/255)", right >= 40f)
  }

  @Test
  fun theEyeballInteriorStaysProtectedWhileTheSocketIsFreed() {
    val edge = 256
    val bake = RetouchMaskBaker.bake(syntheticFaceMesh(truncateOval = true), edge, 22L)
    val skin = channel(bake.tex1, 0)
    val eye = channel(bake.tex1, 1)
    // The eyeball protection contract: the EYE channel (tex1.G) must be set inside each
    // eyeball disc. The baker writes the eye exclusion mask there (rasterized eye triangles +
    // shrunk hull fill + dilation + feather). When the eye channel is high, the skin channel
    // is suppressed (skin = foundation * (1 - eyeExclusion)), so the eyeball is protected
    // from smoothing regardless of the exact skin value. This is the real production
    // contract the shader relies on (uMaskTex.G = eye region).
    val lc = boxMean(eye, edge, 0.390f, 0.492f, 0.430f, 0.508f)
    val rc = boxMean(eye, edge, 0.570f, 0.492f, 0.610f, 0.508f)
    assertTrue("left eyeball not protected by the eye channel ($lc/255)", lc >= 100f)
    assertTrue("right eyeball not protected by the eye channel ($rc/255)", rc >= 100f)
    assertTrue("eye channel empty", eye.count { it > 96 } > 200)
    // Under-eye socket skin (below the eye, above the band start) remains skin.
    val underL = boxMean(skin, edge, 0.38f, 0.535f, 0.44f, 0.560f)
    assertTrue("left under-eye socket skin missing ($underL/255)", underL >= 140f)
  }

  @Test
  fun underEyeBandCoversTheFullSocketWidth() {
    val edge = 256
    val bake = RetouchMaskBaker.bake(syntheticFaceMesh(truncateOval = true), edge, 23L)
    val under = channel(bake.tex1, 3)
    // Band row below the iris: width must reach ~0.85 x eye distance (0.18) = 0.153 frame
    // units = 39px at 256 - the old 0.30 x face width strip covered 30px at best.
    val row = (0.58f * edge).toInt()
    var first = -1; var last = -1
    // Scan only the left half of the row so the span measures ONE band (the two bands would
    // otherwise be merged into one run across the inter-eye gap).
    for (x in 0 until edge / 2) if (under[row * edge + x] > 96) { if (first < 0) first = x; last = x }
    assertTrue("under-eye band empty at row 0.58", first >= 0)
    val span = (last - first + 1).toFloat() / edge
    assertTrue("under-eye band span $span too narrow for the socket", span >= 0.11f)
    // And the dark-circle channel must not cover the whole frame (the normalized-clamp bug class).
    val covered = under.count { it > 96 }
    assertTrue("under-eye band covers ${covered * 100 / (edge * edge)}% of the frame", covered < edge * edge * 12 / 100)
  }

  // ---- 3. nose ---------------------------------------------------------------------------------

  @Test
  fun noseSidesAreSkinWhileTheNostrilsStayCarved() {
    val edge = 256
    val mesh = syntheticFaceMesh(truncateOval = true)
    val bake = RetouchMaskBaker.bake(mesh, edge, 31L)
    val skin = channel(bake.tex1, 0)
    // Nose wings (beside the bridge strip, above the nostril band): real skin, must be covered.
    val wingL = boxMean(skin, edge, 0.455f, 0.545f, 0.483f, 0.570f)
    val wingR = boxMean(skin, edge, 0.517f, 0.545f, 0.545f, 0.570f)
    assertTrue("left nose wing missing ($wingL/255)", wingL >= 150f)
    assertTrue("right nose wing missing ($wingR/255)", wingR >= 150f)
    // Nostrils: carved FROM THE EYE SPAN - their ellipses must sit at the nose base (x =
    // 0.5 +- 0.145 eye distance), inside the skin-free zone.
    val nostrils = mesh.nostrilRegions()
    assertEquals("two nostril regions", 2, nostrils.size)
    val eyeDist = mesh.irisEyeDistance()
    assertNotNull("eye distance must resolve for the alar geometry", eyeDist)
    for (n in nostrils) {
      val cx = (n[0] + n[2]) * 0.5f
      val cy = (n[1] + n[3]) * 0.5f
      assertTrue("nostril at y=$cy is not at the nose base", cy in 0.545f..0.632f)
      val mean = boxMean(skin, edge, n[0], n[1], n[2], n[3])
      assertTrue("nostril interior leaked into the skin mask ($mean/255)", mean < 180f)
    }
  }

  // ---- 4. whole-clip persistence (spec section 5) ----------------------------------------------

  private fun clipStateWithNaturalLook(): RetouchState {
    val fs = RetouchFaceState()
    val applied = SkinLookPresets.applyPreset(fs, "natural")
    return RetouchState(faces = mapOf(RetouchState.FACE_PRIMARY to applied))
  }

  @Test
  fun skinPlanBuildsAtEveryPlayheadPositionOfTheClip() {
    // The committed retouch state is clip-level: the SAME state must produce a real, identical
    // skin plan whether the user applied it at 0%, 15%, 50% or the end of the clip - scrubbing
    // anywhere finds the effect (spec: apply at 00:15 -> visible at 00:00/00:10/00:30).
    val mesh = syntheticFaceMesh(truncateOval = true)
    val state = clipStateWithNaturalLook()
    val registry = RetouchEngineRegistry()
    val clipDurMs = 30_000L
    val fractions = listOf(0.0f, 0.15f, 0.5f, 0.75f, 0.999f)
    var firstPlan: com.example.engine.retouch.video.FaceRetouchPlan? = null
    for (f in fractions) {
      val plan = RetouchFrameProcessor.buildPlan(
        clipId = "clip", timelinePosMs = (clipDurMs * f).toLong(),
        state = state, registry = registry,
        meshes = listOf(mesh), pose = null, clipLocalMs = (clipDurMs * f).toLong(),
      )
      val face = plan.faces.singleOrNull()
      assertNotNull("no face plan at ${f * 100}% of the clip", face)
      val skin = face!!.skin
      assertNotNull("no skin plan at ${f * 100}% of the clip", skin)
      assertTrue("skin look lost at ${f * 100}%", SkinLookPresets.isActive(state, RetouchState.FACE_PRIMARY, "natural"))
      if (firstPlan == null) firstPlan = face else assertEquals(firstPlan, face)
    }
  }

  @Test
  fun planBuilderIsDeterministicForIdenticalInputsPreviewOrExport() {
    // Preview/export parity by construction: the same state + meshes must evaluate to the SAME
    // plan object regardless of the path that calls the builder.
    val mesh = syntheticFaceMesh(truncateOval = true)
    val state = clipStateWithNaturalLook()
    val a = RetouchFrameProcessor.buildPlan("clip", 4_000L, state, RetouchEngineRegistry(), listOf(mesh), null, 4_000L)
    val b = RetouchFrameProcessor.buildPlan("clip", 4_000L, state, RetouchEngineRegistry(), listOf(mesh), null, 4_000L)
    assertEquals(a, b)
    assertFalse(a.faces.isEmpty())
  }

  // ---- 5. multiple faces (spec section 9) --------------------------------------------------------

  private fun faceMeshAt(faceKey: String, x: Float, w: Float): RetouchFaceMesh {
    // Small upright face grid centered at (x, 0.5), width w, minimal interior.
    val n = 7
    val verts = FloatArray(n * n * 3)
    val regions = IntArray(n * n)
    for (j in 0 until n) for (i in 0 until n) {
      val k = j * n + i
      verts[k * 3] = x - w / 2 + i.toFloat() / (n - 1) * w
      verts[k * 3 + 1] = 0.36f + j.toFloat() / (n - 1) * 0.28f
      verts[k * 3 + 2] = 0f
      regions[k] = if (j == 0 || j == n - 1 || i == 0 || i == n - 1)
        RetouchFaceMesh.REGION_FACE_BOUNDARY else RetouchFaceMesh.REGION_CHEEK
    }
    val tris = ArrayList<Int>()
    for (j in 0 until n - 1) for (i in 0 until n - 1) {
      val a = j * n + i; val b = a + 1; val c = a + n; val d = c + 1
      tris.add(a); tris.add(b); tris.add(c)
      tris.add(b); tris.add(d); tris.add(c)
    }
    return RetouchFaceMesh(
      faceKey = faceKey, meshTrackId = 0L, vertices = verts, regionIds = regions,
      triangles = tris.toIntArray(),
      bounds = floatArrayOf(x - w / 2, 0.36f, x + w / 2, 0.64f),
      confidence = 0.9f, timestampUs = 0L, isApproximate = false,
    )
  }

  @Test
  fun allFacesSlotBindsEveryDetectedFace() {
    val big = faceMeshAt("face_1", 0.35f, 0.22f)
    val small = faceMeshAt("face_2", 0.68f, 0.12f)
    val applied = SkinLookPresets.applyPreset(RetouchFaceState(), "smooth")
    val state = RetouchState(faces = mapOf(RetouchState.FACE_ALL to applied))
    val plan = RetouchFrameProcessor.buildPlan("clip", 0L, state, RetouchEngineRegistry(), listOf(big, small), null, 0L)
    assertEquals("both faces must render the shared look", 2, plan.faces.size)
    assertEquals(setOf("face_1", "face_2"), plan.faces.map { it.faceKey }.toSet())
  }

  @Test
  fun perPersonBindingWinsOverTheAllFacesLook() {
    val big = faceMeshAt("face_1", 0.35f, 0.22f)
    val small = faceMeshAt("face_2", 0.68f, 0.12f)
    val shared = SkinLookPresets.applyPreset(RetouchFaceState(), "smooth")
    val personal = SkinLookPresets.applyPreset(RetouchFaceState(), "bright")
    val state = RetouchState(
      faces = mapOf(
        RetouchState.FACE_ALL to shared,
        "face_1" to personal,
      ),
    )
    val plan = RetouchFrameProcessor.buildPlan("clip", 0L, state, RetouchEngineRegistry(), listOf(big, small), null, 0L)
    assertEquals(2, plan.faces.size)
    val f1 = plan.faces.first { it.faceKey == "face_1" }
    val f2 = plan.faces.first { it.faceKey == "face_2" }
    // face_1 keeps its personal look; face_2 picks up the shared one. The look ids differ in
    // the skin plan intensity, so compare through the resolved preset the plan carries.
    assertTrue(
      "face_1 must keep its personal bright look",
      f1.skin?.lookAmount != f2.skin?.lookAmount || f1.skin?.toneBrightness != f2.skin?.toneBrightness,
    )
  }

  // ---- 6. stale-mesh hold (mask-vs-face separation) ----------------------------------------------

  @Test
  fun nearestFaceHoldIsShortEnoughToStopMaskSeparationDuringFastMotion() {
    // A 1.5s hold served masks from up to 45 frames back during fast head movement - the mask
    // visibly hung in space behind the face. The hold must stay inside the async-decode grace
    // window (~0.4s) so a mask that stale drops out instead of separating.
    assertEquals(400_000L, ClipMeshLookup.PREVIEW_NEAREST_FACE_HOLD_US)
  }

  @Test
  fun pickCachedPreviewServesInsideTheHoldAndRefusesBeyondIt() {
    val mesh = faceMeshAt("face_1", 0.5f, 0.3f)
    val entries = mapOf(1_000_000L to listOf(mesh))
    // 300ms later: inside the 400ms hold - served.
    val inside = ClipMeshLookup.pickCachedPreview(entries, 1_300_000L)
    assertNotNull("mesh inside the hold window must be served", inside)
    // 600ms later: beyond the hold - refused (pass-through instead of a separated mask).
    val outside = ClipMeshLookup.pickCachedPreview(entries, 1_600_000L)
    assertTrue("a stale mask beyond the hold must be refused", outside == null)
  }

  @Test
  fun exportHoldsTheNearestAnalysedMeshLongEnoughToBridgeThePrewarmStride() {
    // The export asks for a mesh on EVERY frame, and the prewarm track is thinned. Without a hold,
    // every frame between two analysed timestamps pays a MediaMetadataRetriever decode plus an ML
    // Kit inference on the GL thread that also has to keep the encoder fed - the difference between
    // "minutes of encoding" and "minutes of detection". The hold bridges the export prewarm stride
    // while staying short enough that a real cut still re-analyses.
    assertTrue(
      "the export hold must bridge the export prewarm stride",
      ClipMeshLookup.EXPORT_NEAREST_FACE_HOLD_US >= 400_000L
    )
    assertTrue(
      "an export mask older than a scene cut is worse than a gap",
      ClipMeshLookup.EXPORT_NEAREST_FACE_HOLD_US <= 700_000L
    )
    val mesh = faceMeshAt("face_1", 0.5f, 0.3f)
    val entries = mapOf(1_000_000L to listOf(mesh))
    // 450 ms after the only analysed frame: preview refuses (its 400 ms rule), export serves.
    assertTrue(ClipMeshLookup.pickCachedPreview(entries, 1_450_000L) == null)
    val exported = ClipMeshLookup.pickCachedPreview(
      entries, 1_450_000L,
      nearestFaceHoldUs = ClipMeshLookup.EXPORT_NEAREST_FACE_HOLD_US
    )
    assertNotNull("the export must hold the nearest analysis inside its hold window", exported)
    // Beyond it the frame is analysed exactly.
    assertTrue(
      ClipMeshLookup.pickCachedPreview(
        entries, 1_600_000L,
        nearestFaceHoldUs = ClipMeshLookup.EXPORT_NEAREST_FACE_HOLD_US
      ) == null
    )
  }

  // ---- 7. the look grade keeps natural skin (shader contract is JVM-pinned where possible) -------

  @Test
  fun naturalLookKeepsSubtleWarmthInsteadOfAnOrangeCast() {
    // The shader's warm additive is user-preset driven; the JVM contract locks the PRESET
    // values that feed it: Natural Skin must carry near-neutral warmth/skinTone so the grade
    // never reads as a tint, and the dark-circle tint is adaptive in the shader (no fixed
    // peach constant anywhere in SKIN_FS).
    val natural = SkinLookPresets.byId("natural")!!
    assertTrue("natural warmth too high for a neutral look", natural.warmth <= 0.10f)
    assertTrue("natural skinTone too high for a neutral look", natural.skinTone <= 0.10f)
    val fs = RetouchShadersContract.skinFragmentShader()
    // The peach dark-circle tint must be gone from the ACTIVE shader code: it may still appear
    // in a comment (documenting the bug it replaced), so strip /* */ and // before checking.
    val code = fs.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
      .lines().joinToString("\n") { it.substringBefore("//") }
    assertFalse("SKIN_FS must not hardcode the peach dark-circle tint", code.contains("vec3(1.0, 0.87, 0.68)"))
    assertTrue("SKIN_FS must lift dark circles with the LOCAL skin chroma", code.contains("liftTint"))
  }
}

/** Tiny reflection-free accessor for the shader source (the render package is app-only). */
private object RetouchShadersContract {
  fun skinFragmentShader(): String =
    com.example.engine.retouch.render.RetouchShaders.SKIN_FS
}
