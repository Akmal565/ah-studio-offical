package com.example.engine.composition.gpu

import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.Vec2
import com.example.engine.retouch.core.RetouchMaskBaker
import com.example.engine.retouch.detection.RetouchDetection
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.mesh.RetouchFaceSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Executable contract of the retouch MASK coordinate pipeline: RetouchMaskBaker (CPU, y-down)
 * -> RetouchRenderEngine row-flip upload (v-up) -> retouchMaskAffine -> shader sample.
 *
 * THE REGRESSION THIS PINS ("chest mask" bug): the affine used to map vUv to frame Y-DOWN
 * coordinates, so every mask-driven pass sampled the row-flipped textures at the mirrored
 * rows - a face near the top of a portrait video had its skin/makeup/lighting rendered
 * mid-torso (exactly the user-reported screenshot: foundation ellipse on the chest while the
 * detection overlay stayed on the face). These tests run the whole chain in pure JVM:
 * bake -> replicate the GL row flip -> map vUv through the affine -> nearest-sample.
 */
class RetouchMaskSpaceTest {

  // ---- helpers -------------------------------------------------------------------------------

  /** Row flip exactly as RetouchRenderEngine.uploadRgba performs it before glTexImage2D. */
  private fun rowFlip(data: ByteArray, edge: Int): ByteArray {
    val out = ByteArray(data.size)
    val row = edge * 4
    for (y in 0 until edge) System.arraycopy(data, y * row, out, (edge - 1 - y) * row, row)
    return out
  }

  /** Nearest sample of the R channel at v-up texture coords (u, v in 0..1). */
  private fun sampleR(flipped: ByteArray, edge: Int, u: Float, v: Float): Float {
    val x = (u.coerceIn(0f, 1f) * (edge - 1)).toInt()
    val y = (v.coerceIn(0f, 1f) * (edge - 1)).toInt()
    return (flipped[(y * edge + x) * 4].toInt() and 0xFF) / 255f
  }

  private fun sampleRUv(flipped: ByteArray, edge: Int, uv: Pair<Float, Float>): Float =
    sampleR(flipped, edge, uv.first, uv.second)

  /** Shader-side maskUv(): muv = M * (vUv - o) with [a, b, c, d, ox, oy]. */
  private fun maskUv(affine: FloatArray, vU: Float, vV: Float): Pair<Float, Float> {
    val dx = vU - affine[4]; val dy = vV - affine[5]
    return (affine[0] * dx + affine[1] * dy) to (affine[2] * dx + affine[3] * dy)
  }

  /** Synthetic detection-driven mesh: one face oval at the TOP of an upright frame (portrait). */
  private fun topFaceMesh(
    cx: Float = 0.5f, cy: Float = 0.20f, rx: Float = 0.14f, ry: Float = 0.11f,
  ): RetouchFaceMesh {
    val segments = 28
    val verts = ArrayList<Float>((segments + 1) * 3)
    val regions = ArrayList<Int>(segments + 1)
    val tris = ArrayList<Int>(segments * 3)
    val start = 0
    for (s in 0 until segments) {
      val ang = (s.toFloat() / segments) * 2f * Math.PI.toFloat()
      verts += cx + (kotlin.math.cos(ang) * rx)
      verts += cy + (kotlin.math.sin(ang) * ry)
      verts += 0f
      regions += RetouchFaceMesh.REGION_FACE_BOUNDARY
    }
    val centerIdx = segments
    verts += cx; verts += cy; verts += 0f; regions += RetouchFaceMesh.REGION_FACE_BOUNDARY
    for (s in 0 until segments) {
      tris += centerIdx; tris += start + s; tris += start + (s + 1) % segments
    }
    return RetouchFaceMesh(
      faceKey = "face_1", meshTrackId = 1L,
      vertices = verts.toFloatArray(), regionIds = regions.toIntArray(), triangles = tris.toIntArray(),
      bounds = floatArrayOf(cx - rx, cy - ry, cx + rx, cy + ry),
      confidence = 1f, timestampUs = 0L, isApproximate = false,
    )
  }

  private fun bakedSkin(mesh: RetouchFaceMesh, edge: Int = 64): ByteArray {
    val bake = RetouchMaskBaker.bake(mesh, edge, 7L)
    return bake.tex1
  }

  // ---- 1. the affine itself -------------------------------------------------------------------

  @Test
  fun identityPlacementYieldsIdentityAffine() {
    // Full-bleed, unrotated: frame (fx, fy) y-down -> vUv (fx, 1-fy). The mask textures were
    // uploaded row-flipped precisely so this case samples at vUv unchanged.
    val affine = retouchMaskAffine { fx, fy -> fx to (1f - fy) }
    val expected = floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f)
    for (i in expected.indices) assertEquals(expected[i], affine[i], 1e-4f)
  }

  @Test
  fun affineMapsVUvToMaskVUp_notFrameYDown() {
    // For the identity placement, the vUv of a frame point (0.5, 0.2) y-down is (0.5, 0.8).
    // The mask texel for that frame point lives at v-up 0.8 too (row-flipped upload), so the
    // affine must return (0.5, 0.8) - NOT (0.5, 0.2), which is what the old buggy code returned.
    val affine = retouchMaskAffine { fx, fy -> fx to (1f - fy) }
    val (mx, my) = maskUv(affine, 0.5f, 0.8f)
    assertEquals(0.5f, mx, 1e-4f)
    assertEquals(0.8f, my, 1e-4f)
  }

  // ---- 2. the full bake -> flip -> affine -> sample chain -------------------------------------

  @Test
  fun faceMaskSamplesOnTheFace_notOnTheMirroredBody() {
    val edge = 64
    val mesh = topFaceMesh() // face at y 0.09..0.31 (top of a portrait frame)
    val flipped = rowFlip(bakedSkin(mesh, edge), edge)
    val affine = retouchMaskAffine { fx, fy -> fx to (1f - fy) }

    // vUv of the face center (frame y-down 0.20 -> v 0.80): must hit the baked skin.
    val skinAtFace = sampleRUv(flipped, edge, maskUv(affine, 0.5f, 1f - 0.20f))
    assertTrue("expected skin ON the face, got $skinAtFace", skinAtFace > 0.6f)

    // The mirrored frame point (y-down 0.80 -> vUv v 0.20) is the CHEST: must stay empty.
    // With the old y-down affine this exact sample returned the face mask -> the chest lit up.
    val skinAtMirror = sampleRUv(flipped, edge, maskUv(affine, 0.5f, 1f - 0.80f))
    assertTrue("expected NO skin at the mirrored point, got $skinAtMirror", skinAtMirror < 0.1f)

    // Forehead-ish (inside the oval, above center) and below the chin: on / off.
    val skinAbove = sampleRUv(flipped, edge, maskUv(affine, 0.5f, 1f - 0.14f))
    assertTrue("expected skin inside the oval top, got $skinAbove", skinAbove > 0.6f)
    val skinBelowChin = sampleRUv(flipped, edge, maskUv(affine, 0.5f, 1f - 0.40f))
    assertTrue("expected no skin below the chin, got $skinBelowChin", skinBelowChin < 0.1f)
  }

  @Test
  fun rotatedPortraitPlacementKeepsMaskOnTheFace() {
    // Portrait video stored as landscape 1920x1080 with container rotation 90: upright frame
    // 1080x1920. The face sits at the top-center of the UPRIGHT frame; the placement (the same
    // maths the compositor and the detection overlay share) must carry it through the rotation.
    val placement = com.ahstudio.face.deformation.FaceWarpMapper.Placement.forClip(
      viewportWidth = 1080, viewportHeight = 1920,
      rawWidth = 1920, rawHeight = 1080,
      naturalRotation = 90, userRotation = 0,
      flipHorizontal = false, flipVertical = false,
      cropScale = 1f, cropOffsetX = 0f, cropOffsetY = 0f,
    )
    val frameToVUv = { fx: Float, fy: Float ->
      val px = com.ahstudio.face.deformation.FaceWarpMapper.pointToViewportPx(placement, Vec2(fx, fy))
      (px.x / 1080f) to (1f - px.y / 1920f)
    }
    val edge = 64
    val mesh = topFaceMesh()
    val flipped = rowFlip(bakedSkin(mesh, edge), edge)
    val affine = retouchMaskAffine(frameToVUv)

    val faceUv = frameToVUv(0.5f, 0.20f)
    val skinAtFace = sampleRUv(flipped, edge, maskUv(affine, faceUv.first, faceUv.second))
    assertTrue("rotated portrait: expected skin ON the face, got $skinAtFace", skinAtFace > 0.6f)

    val mirrorUv = frameToVUv(0.5f, 0.80f)
    val skinAtMirror = sampleRUv(flipped, edge, maskUv(affine, mirrorUv.first, mirrorUv.second))
    assertTrue("rotated portrait: expected NO skin at the mirrored point, got $skinAtMirror", skinAtMirror < 0.1f)
  }

  @Test
  fun cropAndKeyframePlacementKeepsMaskOnTheFace() {
    // Center crop 0.6 + keyframe zoom/pan: the mask affine must track the same placement the
    // pixels get, so the face stays covered at every transform.
    val placement = com.ahstudio.face.deformation.FaceWarpMapper.Placement.forClip(
      viewportWidth = 1080, viewportHeight = 1920,
      rawWidth = 1080, rawHeight = 1920,
      naturalRotation = 0, userRotation = 0,
      flipHorizontal = false, flipVertical = false,
      cropScale = 0.6f, cropOffsetX = 0.05f, cropOffsetY = -0.02f,
      kfScaleX = 1.15f, kfScaleY = 1.15f, kfRotation = 0f, kfPosX = 0.03f, kfPosY = -0.04f,
    )
    val frameToVUv = { fx: Float, fy: Float ->
      val px = com.ahstudio.face.deformation.FaceWarpMapper.pointToViewportPx(placement, Vec2(fx, fy))
      (px.x / 1080f) to (1f - px.y / 1920f)
    }
    val edge = 64
    val mesh = topFaceMesh()
    val flipped = rowFlip(bakedSkin(mesh, edge), edge)
    val affine = retouchMaskAffine(frameToVUv)

    val faceUv = frameToVUv(0.5f, 0.20f)
    val skinAtFace = sampleRUv(flipped, edge, maskUv(affine, faceUv.first, faceUv.second))
    assertTrue("cropped/zoomed: expected skin ON the face, got $skinAtFace", skinAtFace > 0.6f)

    val mirrorUv = frameToVUv(0.5f, 0.80f)
    val skinAtMirror = sampleRUv(flipped, edge, maskUv(affine, mirrorUv.first, mirrorUv.second))
    assertTrue("cropped/zoomed: expected NO skin at the mirrored point, got $skinAtMirror", skinAtMirror < 0.1f)
  }

  // ---- 3. honest detection status (no fake success) --------------------------------------------

  @Test
  fun detectionStatusReportsExactReasons_neverFakesAFace() {
    val fakeMesh = topFaceMesh()
    val meshSource = object : RetouchFaceSource {
      override fun meshAt(clipId: String, sourceTimeUs: Long, blocking: Boolean) =
        if (sourceTimeUs == 100L) listOf(fakeMesh) else emptyList()
      override fun warmAll(clipId: String, timesUs: List<Long>, deadlineMs: Long) = 0
    }
    val emptyBoxSource = object : com.ahstudio.face.deformation.FaceWarpFaceSource {
      override fun facesAt(clipId: String, sourceTimeUs: Long, blocking: Boolean) = emptyList<com.ahstudio.face.core.TrackedFace>()
    }
    val prevMesh = RetouchDetection.meshSource
    val prevBox = RetouchDetection.boxSource
    try {
      // ok: real mesh at the requested frame.
      RetouchDetection.meshSource = meshSource
      RetouchDetection.boxSource = emptyBoxSource
      assertEquals(1, RetouchDetection.meshesAt("c1", 100L, false).size)
      assertEquals("ok", RetouchDetection.statusFor("c1")?.reason)

      // no_result_yet: sources exist, nothing cached at this frame yet (analysis still running).
      RetouchDetection.meshesAt("c1", 200L, false)
      assertEquals("no_result_yet", RetouchDetection.statusFor("c1")?.reason)

      // no_source: nothing installed at all.
      RetouchDetection.meshSource = null
      RetouchDetection.boxSource = null
      assertEquals(0, RetouchDetection.meshesAt("c2", 100L, false).size)
      assertEquals("no_source", RetouchDetection.statusFor("c2")?.reason)

      // no_face_at_time: the detector genuinely ran and found no face.
      RetouchDetection.meshSource = null
      RetouchDetection.boxSource = emptyBoxSource
      assertEquals(0, RetouchDetection.meshesAt("c3", 100L, true).size)
      assertEquals("no_face_at_time", RetouchDetection.statusFor("c3")?.reason)

      // approximate_box: mesh detector unavailable, box-level fallback still detection-driven.
      RetouchDetection.meshSource = null
      RetouchDetection.boxSource = object : com.ahstudio.face.deformation.FaceWarpFaceSource {
        override fun facesAt(clipId: String, sourceTimeUs: Long, blocking: Boolean) =
          listOf(
            com.ahstudio.face.core.TrackedFace(
              trackId = FaceTrackId(1L), detectorTrackId = null, timestampUs = 100L,
              bounds = com.ahstudio.face.core.FaceBounds(0.36f, 0.09f, 0.64f, 0.31f),
              rotation = com.ahstudio.face.core.FaceRotation(0f, 0f, 0f),
              landmarks = null, classification = null, confidence = 0.9f,
              state = FaceTrackState.DETECTED, interOcular = 0.08f,
            ),
          )
      }
      val approx = RetouchDetection.meshesAt("c4", 100L, false)
      assertEquals(1, approx.size)
      assertTrue(approx[0].isApproximate)
      assertEquals("approximate_box", RetouchDetection.statusFor("c4")?.reason)
    } finally {
      RetouchDetection.meshSource = prevMesh
      RetouchDetection.boxSource = prevBox
    }
  }
}
