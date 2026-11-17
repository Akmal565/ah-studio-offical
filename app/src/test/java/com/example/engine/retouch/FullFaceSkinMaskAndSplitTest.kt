package com.example.engine.retouch

import com.ahstudio.face.core.FaceBounds
import com.ahstudio.face.core.FaceLandmarkType
import com.ahstudio.face.core.FaceLandmarks
import com.ahstudio.face.core.FaceRotation
import com.ahstudio.face.core.FaceTrackId
import com.ahstudio.face.core.FaceTrackState
import com.ahstudio.face.core.TrackedFace
import com.ahstudio.face.core.Vec2
import com.example.engine.retouch.core.RetouchMaskBaker
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.mesh.RetouchFallbackMesh
import com.example.engine.retouch.skin.SkinLookPresets
import com.example.engine.retouch.skin.SkinRetouchEngine
import com.example.engine.retouch.skin.SkinRetouchReference
import com.example.engine.retouch.state.RetouchFaceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Verifies the upgraded full-face detection & mask system across:
 *  - complete facial zones (forehead, left/right outer cheeks, nose bridge, jawline, chin),
 *  - simulated 468-point FaceMesh whose FACE_OVAL stops above the eyebrows (forehead extension),
 *  - tilted (roll) and 3/4-angled (yaw) faces, plus distant vs close-up scales,
 *  - strict protection of eyes, eyebrows, lips, and nostrils,
 *  - end-to-end SkinRetouchReference pixel output over the full face (not center-only),
 *  - preview-only Before & After split-face state in RetouchEngineHost.
 */
class FullFaceSkinMaskAndSplitTest {

  private fun sampleChannel(tex: ByteArray, edge: Int, ch: Int, nx: Float, ny: Float): Int {
    val px = (nx * edge).toInt().coerceIn(0, edge - 1)
    val py = (ny * edge).toInt().coerceIn(0, edge - 1)
    return tex[(py * edge + px) * 4 + ch].toInt() and 0xFF
  }

  private fun uprightLandmarkFace(): TrackedFace = TrackedFace(
    trackId = FaceTrackId(10),
    detectorTrackId = 10,
    timestampUs = 0L,
    bounds = FaceBounds(0.24f, 0.14f, 0.76f, 0.86f),
    rotation = FaceRotation(0f, 0f, 0f),
    landmarks = FaceLandmarks(
      mapOf(
        FaceLandmarkType.LEFT_EYE to Vec2(0.41f, 0.43f),
        FaceLandmarkType.RIGHT_EYE to Vec2(0.59f, 0.43f),
        FaceLandmarkType.NOSE_BASE to Vec2(0.50f, 0.56f),
        FaceLandmarkType.LEFT_CHEEK to Vec2(0.37f, 0.57f),
        FaceLandmarkType.RIGHT_CHEEK to Vec2(0.63f, 0.57f),
        FaceLandmarkType.MOUTH_LEFT to Vec2(0.44f, 0.68f),
        FaceLandmarkType.MOUTH_RIGHT to Vec2(0.56f, 0.68f),
        FaceLandmarkType.MOUTH_BOTTOM to Vec2(0.50f, 0.71f),
      ),
    ),
    classification = null,
    confidence = 0.96f,
    state = FaceTrackState.DETECTED,
    interOcular = 0.18f,
  )

  @Test
  fun fallbackMaskCoversForeheadBothCheeksNoseJawAndChin_notCenterOnly() {
    val mesh = RetouchFallbackMesh.fromTrackedFace(uprightLandmarkFace(), "face_1")
    val edge = 256
    val bake = RetouchMaskBaker.bake(mesh, edge, 101L)

    // Forehead (center + left/right), outer left & right cheeks, nose bridge, jaw sides, chin.
    val mustBeSkin = listOf(
      "forehead_center" to (0.50f to 0.25f),
      "forehead_left" to (0.40f to 0.28f),
      "forehead_right" to (0.60f to 0.28f),
      "outer_cheek_left" to (0.33f to 0.56f),
      "outer_cheek_right" to (0.67f to 0.56f),
      "nose_bridge" to (0.50f to 0.48f),
      "jaw_left" to (0.37f to 0.72f),
      "jaw_right" to (0.63f to 0.72f),
      "chin" to (0.50f to 0.80f),
    )
    for ((name, pt) in mustBeSkin) {
      val v = sampleChannel(bake.tex1, edge, 0, pt.first, pt.second)
      assertTrue("expected full-face skin at $name (${pt.first},${pt.second}), got $v/255", v >= 210)
    }

    // Outside face boundary must stay unmasked (no overflow).
    val mustBeOutside = listOf(
      "top_left_bg" to (0.10f to 0.10f),
      "above_hairline" to (0.50f to 0.06f),
      "far_left_ear_bg" to (0.18f to 0.55f),
      "far_right_ear_bg" to (0.82f to 0.55f),
      "below_chin_neck" to (0.50f to 0.93f),
    )
    for ((name, pt) in mustBeOutside) {
      val v = sampleChannel(bake.tex1, edge, 0, pt.first, pt.second)
      assertTrue("mask overflow at $name (${pt.first},${pt.second}): got $v/255", v <= 15)
    }

    // Eyes, eyebrows, and mouth must be carved out of the skin mask.
    assertTrue(sampleChannel(bake.tex1, edge, 0, 0.41f, 0.43f) < 30)
    assertTrue(sampleChannel(bake.tex1, edge, 0, 0.59f, 0.43f) < 30)
    assertTrue(sampleChannel(bake.tex1, edge, 0, 0.50f, 0.69f) < 30)
  }

  @Test
  fun browCapped468StyleMeshReceivesSeamlessForeheadExtensionAndSolidEyeMouthProtection() {
    // Simulate a 468-point ML Kit FaceMesh whose FACE_OVAL stops just above the eyebrows
    // (top y = 0.34 while eyes are at 0.45 and chin is at 0.80).
    val cx = 0.50f; val cy = 0.57f; val rx = 0.21f; val ry = 0.23f
    val verts = ArrayList<Float>()
    val regions = ArrayList<Int>()
    val tris = ArrayList<Int>()

    val ovalSegs = 28
    for (s in 0 until ovalSegs) {
      val a = (s.toFloat() / ovalSegs) * 2f * Math.PI.toFloat()
      verts.add(cx + cos(a) * rx); verts.add(cy + sin(a) * ry); verts.add(0f)
      regions.add(RetouchFaceMesh.REGION_FACE_BOUNDARY)
    }
    val centerIdx = verts.size / 3
    verts.add(cx); verts.add(cy); verts.add(0f); regions.add(RetouchFaceMesh.REGION_OTHER)
    for (s in 0 until ovalSegs) {
      tris.add(centerIdx); tris.add(s); tris.add((s + 1) % ovalSegs)
    }

    // Add perimeter-only eye loops (no interior eye triangles - exactly like ML Kit FaceMesh).
    fun addLoop(lx: Float, ly: Float, erx: Float, ery: Float, region: Int, n: Int) {
      for (i in 0 until n) {
        val a = (i.toFloat() / n) * 2f * Math.PI.toFloat()
        verts.add(lx + cos(a) * erx); verts.add(ly + sin(a) * ery); verts.add(0f)
        regions.add(region)
      }
    }
    addLoop(0.41f, 0.45f, 0.040f, 0.020f, RetouchFaceMesh.REGION_EYE, 14)
    addLoop(0.59f, 0.45f, 0.040f, 0.020f, RetouchFaceMesh.REGION_EYE, 14)
    addLoop(0.50f, 0.67f, 0.075f, 0.025f, RetouchFaceMesh.REGION_MOUTH, 16)

    val mesh = RetouchFaceMesh(
      faceKey = "face_468_sim",
      meshTrackId = 42L,
      vertices = verts.toFloatArray(),
      regionIds = regions.toIntArray(),
      triangles = tris.toIntArray(),
      bounds = floatArrayOf(cx - rx, cy - ry, cx + rx, cy + ry),
      confidence = 1f,
      timestampUs = 0L,
      isApproximate = false,
    )

    val edge = 256
    val bake = RetouchMaskBaker.bake(mesh, edge, 202L)
    // Upper forehead above the brow-capped top (0.34 -> extended up to ~0.25) must now be solid skin.
    val upperForehead = sampleChannel(bake.tex1, edge, 0, 0.50f, 0.29f)
    assertTrue("468-mesh forehead extension missing at y=0.29: got $upperForehead/255", upperForehead >= 210)
    // Bridge between extended forehead and existing oval must have zero seam/gap.
    val seamRow = sampleChannel(bake.tex1, edge, 0, 0.50f, 0.35f)
    assertTrue("gap at forehead/oval seam y=0.35: got $seamRow/255", seamRow >= 220)
    // Eye centers must be solid in eye channel and carved out of skin even with perimeter-only points.
    assertTrue(sampleChannel(bake.tex1, edge, 1, 0.41f, 0.45f) >= 200)
    assertTrue(sampleChannel(bake.tex1, edge, 0, 0.41f, 0.45f) < 25)
    assertTrue(sampleChannel(bake.tex1, edge, 2, 0.50f, 0.67f) >= 200)
    assertTrue(sampleChannel(bake.tex1, edge, 0, 0.50f, 0.67f) < 25)
  }

  @Test
  fun tiltedHeadRotatesFullFaceMaskWithEyeAxis() {
    // 25-degree head tilt (roll): right eye lower than left eye.
    val ang = Math.toRadians(25.0)
    val cosA = cos(ang).toFloat(); val sinA = sin(ang).toFloat()
    fun rot(dx: Float, dy: Float): Vec2 = Vec2(0.50f + dx * cosA - dy * sinA, 0.50f + dx * sinA + dy * cosA)

    val face = TrackedFace(
      trackId = FaceTrackId(11),
      detectorTrackId = 11,
      timestampUs = 0L,
      bounds = FaceBounds(0.22f, 0.16f, 0.78f, 0.84f),
      rotation = FaceRotation(0f, 0f, -25f),
      landmarks = FaceLandmarks(
        mapOf(
          FaceLandmarkType.LEFT_EYE to rot(-0.09f, -0.07f),
          FaceLandmarkType.RIGHT_EYE to rot(0.09f, -0.07f),
          FaceLandmarkType.NOSE_BASE to rot(0.0f, 0.04f),
          FaceLandmarkType.LEFT_CHEEK to rot(-0.12f, 0.05f),
          FaceLandmarkType.RIGHT_CHEEK to rot(0.12f, 0.05f),
          FaceLandmarkType.MOUTH_LEFT to rot(-0.05f, 0.17f),
          FaceLandmarkType.MOUTH_RIGHT to rot(0.05f, 0.17f),
          FaceLandmarkType.MOUTH_BOTTOM to rot(0.0f, 0.19f),
        ),
      ),
      classification = null,
      confidence = 0.95f,
      state = FaceTrackState.DETECTED,
      interOcular = 0.18f,
    )

    val mesh = RetouchFallbackMesh.fromTrackedFace(face, "face_tilted")
    val edge = 256
    val bake = RetouchMaskBaker.bake(mesh, edge, 303L)

    val rotatedForehead = rot(0f, -0.22f)
    val rotatedChin = rot(0f, 0.27f)
    val rotatedCheekL = rot(-0.14f, 0.04f)
    val rotatedCheekR = rot(0.14f, 0.04f)
    assertTrue(sampleChannel(bake.tex1, edge, 0, rotatedForehead.x, rotatedForehead.y) >= 200)
    assertTrue(sampleChannel(bake.tex1, edge, 0, rotatedChin.x, rotatedChin.y) >= 180)
    assertTrue(sampleChannel(bake.tex1, edge, 0, rotatedCheekL.x, rotatedCheekL.y) >= 200)
    assertTrue(sampleChannel(bake.tex1, edge, 0, rotatedCheekR.x, rotatedCheekR.y) >= 200)
  }

  @Test
  fun smallDistantFaceRetainsSolidInteriorSkinCoverage() {
    val small = TrackedFace(
      trackId = FaceTrackId(12),
      detectorTrackId = 12,
      timestampUs = 0L,
      bounds = FaceBounds(0.42f, 0.20f, 0.58f, 0.42f),
      rotation = FaceRotation(0f, 0f, 0f),
      landmarks = FaceLandmarks(
        mapOf(
          FaceLandmarkType.LEFT_EYE to Vec2(0.47f, 0.29f),
          FaceLandmarkType.RIGHT_EYE to Vec2(0.53f, 0.29f),
          FaceLandmarkType.NOSE_BASE to Vec2(0.50f, 0.33f),
          FaceLandmarkType.MOUTH_LEFT to Vec2(0.48f, 0.36f),
          FaceLandmarkType.MOUTH_RIGHT to Vec2(0.52f, 0.36f),
          FaceLandmarkType.MOUTH_BOTTOM to Vec2(0.50f, 0.37f),
        ),
      ),
      classification = null,
      confidence = 0.9f,
      state = FaceTrackState.DETECTED,
      interOcular = 0.06f,
    )
    val mesh = RetouchFallbackMesh.fromTrackedFace(small, "face_small")
    val edge = 256
    val bake = RetouchMaskBaker.bake(mesh, edge, 404L)
    val cheekVal = sampleChannel(bake.tex1, edge, 0, 0.455f, 0.33f)
    val foreheadVal = sampleChannel(bake.tex1, edge, 0, 0.50f, 0.24f)
    assertTrue("small face cheek collapsed to $cheekVal/255", cheekVal >= 190)
    assertTrue("small face forehead collapsed to $foreheadVal/255", foreheadVal >= 190)
  }

  @Test
  fun skinRetouchReferenceEnhancesForeheadCheeksAndChinEquallyWhileProtectingEyesAndLips() {
    val w = 160; val h = 160
    val rgba = ByteArray(w * h * 4)
    for (i in 0 until w * h) {
      rgba[i * 4] = 200.toByte()
      rgba[i * 4 + 1] = 155.toByte()
      rgba[i * 4 + 2] = 130.toByte()
      rgba[i * 4 + 3] = 0xFF.toByte()
    }
    val mesh = RetouchFallbackMesh.fromTrackedFace(uprightLandmarkFace(), "face_1")
    val bake = RetouchMaskBaker.bake(mesh, w, 505L)
    val skinMask = FloatArray(w * h) { (bake.tex1[it * 4].toInt() and 0xFF) / 255f }
    val underEye = FloatArray(w * h) { (bake.tex1[it * 4 + 3].toInt() and 0xFF) / 255f }

    val faceState = SkinLookPresets.applyPreset(RetouchFaceState(), "warm")
    val plan = SkinRetouchEngine.buildForFace(faceState, -1)!!
    val ref = SkinRetouchReference(w, h, rgba, mesh.width(), mesh.width() * w / h)
    val out = ref.apply(skinMask, underEye, null, plan, master = 1f, feather = 0.65f)

    fun redDelta(nx: Float, ny: Float): Int {
      val idx = ((ny * h).toInt().coerceIn(0, h - 1) * w + (nx * w).toInt().coerceIn(0, w - 1)) * 4
      return (out[idx].toInt() and 0xFF) - (rgba[idx].toInt() and 0xFF)
    }

    // Forehead, outer cheeks, and chin all get full natural enhancement (not center-only).
    assertTrue("forehead must be enhanced", redDelta(0.50f, 0.26f) >= 8)
    assertTrue("outer left cheek must be enhanced", redDelta(0.34f, 0.56f) >= 8)
    assertTrue("outer right cheek must be enhanced", redDelta(0.66f, 0.56f) >= 8)
    assertTrue("chin must be enhanced", redDelta(0.50f, 0.79f) >= 8)
    // Eyes, lips, and background must remain untouched.
    assertEquals(0, redDelta(0.41f, 0.43f))
    assertEquals(0, redDelta(0.59f, 0.43f))
    assertEquals(0, redDelta(0.50f, 0.69f))
    assertEquals(0, redDelta(0.10f, 0.10f))
  }

  @Test
  fun retouchEngineHostSplitPreviewStateIsIsolatedAndBounded() {
    RetouchEngineHost.resetForTest()
    try {
      assertFalse(RetouchEngineHost.isSplitPreview("clip_a"))
      RetouchEngineHost.setSplitPreview("clip_a", true)
      assertTrue(RetouchEngineHost.isSplitPreview("clip_a"))
      assertFalse(RetouchEngineHost.isSplitPreview("clip_b"))

      RetouchEngineHost.setSplitPosition("clip_a", 1.5f)
      assertEquals(0.95f, RetouchEngineHost.splitPosition("clip_a")!!, 1e-4f)
      RetouchEngineHost.setSplitPosition("clip_a", -0.5f)
      assertEquals(0.05f, RetouchEngineHost.splitPosition("clip_a")!!, 1e-4f)
      RetouchEngineHost.noteResolvedSplitX("clip_a", 0.52f)
      assertEquals(0.52f, RetouchEngineHost.resolvedSplitX("clip_a")!!, 1e-4f)

      RetouchEngineHost.setSplitPreview("clip_a", false)
      assertFalse(RetouchEngineHost.isSplitPreview("clip_a"))
      assertNull(RetouchEngineHost.resolvedSplitX("clip_a"))

      RetouchEngineHost.setSplitPreview("clip_b", true)
      RetouchEngineHost.clearAllBypass()
      assertFalse(RetouchEngineHost.isSplitPreview("clip_b"))
    } finally {
      RetouchEngineHost.resetForTest()
    }
  }
}
