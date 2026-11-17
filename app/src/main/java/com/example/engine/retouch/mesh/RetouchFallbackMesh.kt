package com.example.engine.retouch.mesh

import com.ahstudio.face.core.FaceLandmarkType
import com.ahstudio.face.core.TrackedFace
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Builds a full-face, orientation-aware [RetouchFaceMesh] from the ML Kit face box + landmarks
 * when the 468-point mesh detector is unavailable (or degraded).
 *
 * Full-face coverage (not a center-only blob):
 *  - derives the face's true local axes `(uVec, vVec)` from the eye pair (falling back to
 *    `face.rotation.eulerZ`), so tilted/angled heads rotate the entire mask cleanly;
 *  - models an anatomical face silhouette (broad rounded forehead arch, full temples & outer
 *    cheeks, tapered jawline, rounded chin) sized from the landmarks (ear/cheek/eye span and
 *    eye-to-mouth pitch) rather than an undersized `cheekSpan * 1.12` center ellipse or an
 *    inflated hair/background detection box;
 *  - adapts laterally for head yaw (`eulerY` / nose offset) so 3/4 views stay inside the face
 *    contour without overflowing onto background;
 *  - keeps all feature exclusions (eyes, eyebrows, lips, nose/nostrils) in the same oriented
 *    coordinate frame so facial details stay sharp and protected.
 */
object RetouchFallbackMesh {

  fun fromTrackedFace(face: TrackedFace, faceKey: String): RetouchFaceMesh {
    val b = face.bounds
    val lm = face.landmarks
    fun pt(t: FaceLandmarkType, fallback: Pair<Float, Float>): Pair<Float, Float> {
      val v = lm?.get(t)
      return if (v != null) v.x to v.y else fallback
    }

    val rollRad = Math.toRadians((-face.rotation.eulerZ).toDouble()).toFloat()
    val eyeL = pt(FaceLandmarkType.LEFT_EYE, b.centerX - b.width * 0.21f to b.top + b.height * 0.39f)
    val eyeR = pt(FaceLandmarkType.RIGHT_EYE, b.centerX + b.width * 0.21f to b.top + b.height * 0.39f)
    val hasBothEyes = lm?.get(FaceLandmarkType.LEFT_EYE) != null && lm.get(FaceLandmarkType.RIGHT_EYE) != null
    val nose = pt(FaceLandmarkType.NOSE_BASE, b.centerX to b.top + b.height * 0.58f)
    val mouthC = lm?.mouthCenter?.let { it.x to it.y }
      ?: (b.centerX to b.top + b.height * 0.75f)
    val cheekL = lm?.get(FaceLandmarkType.LEFT_CHEEK)
    val cheekR = lm?.get(FaceLandmarkType.RIGHT_CHEEK)
    val earL = lm?.get(FaceLandmarkType.LEFT_EAR_TIP) ?: lm?.get(FaceLandmarkType.LEFT_EAR_LOBE)
    val earR = lm?.get(FaceLandmarkType.RIGHT_EAR_TIP) ?: lm?.get(FaceLandmarkType.RIGHT_EAR_LOBE)

    // --- 1) Local oriented face axes (uVec: left->right across eyes, vVec: forehead->chin) ---
    val eyeCenterX = (eyeL.first + eyeR.first) * 0.5f
    val eyeCenterY = (eyeL.second + eyeR.second) * 0.5f
    var ux: Float
    var uy: Float
    val rawEyeDist = hypot(eyeR.first - eyeL.first, eyeR.second - eyeL.second)
    if (hasBothEyes && rawEyeDist > 1e-4f) {
      ux = (eyeR.first - eyeL.first) / rawEyeDist
      uy = (eyeR.second - eyeL.second) / rawEyeDist
    } else {
      ux = cos(rollRad)
      uy = sin(rollRad)
    }
    var vx = -uy
    var vy = ux
    // Ensure vVec points downward from eyes toward the mouth/chin (handles mirrored frames).
    if ((mouthC.first - eyeCenterX) * vx + (mouthC.second - eyeCenterY) * vy < 0f) {
      ux = -ux; uy = -uy
      vx = -vx; vy = -vy
    }

    val eyeDist = rawEyeDist.coerceAtLeast(b.width * 0.20f)
    val eyeMouth = ((mouthC.first - eyeCenterX) * vx + (mouthC.second - eyeCenterY) * vy)
      .coerceAtLeast(b.height * 0.16f)

    // --- 2) Full-face dimensions from anatomical proportions, hugging landmarks ---
    // Canonical adult face: eye line -> mouth center is ~35% of hairline->chin height;
    // ear-to-ear span is ~90% of facial width, cheek landmarks sit at ~66-70% of cheek width,
    // and inter-ocular center distance is ~43% of face width.
    val hasCheeks = cheekL != null && cheekR != null
    val hasEars = earL != null && earR != null
    val cheekSpan = if (hasCheeks) {
      abs((cheekR!!.x - cheekL!!.x) * ux + (cheekR.y - cheekL.y) * uy)
    } else 0f
    val earSpan = if (hasEars) {
      abs((earR!!.x - earL!!.x) * ux + (earR.y - earL.y) * uy)
    } else 0f

    val landmarkWidth = when {
      hasEars && earSpan > eyeDist * 1.4f -> maxOf(earSpan * 0.90f, eyeDist * 2.25f)
      hasCheeks -> maxOf(cheekSpan * 1.48f, eyeDist * 2.30f)
      hasBothEyes -> eyeDist * 2.32f
      else -> b.width * 0.88f
    }
    val faceW = landmarkWidth.coerceIn(b.width * 0.52f, b.width * 0.96f)
    val faceH = if (lm?.mouthCenter != null || hasBothEyes) {
      (eyeMouth / 0.35f).coerceIn(b.height * 0.72f, b.height * 1.04f)
    } else {
      b.height * 0.94f
    }

    // --- 3) Yaw adaptation (3/4 & side-angled faces) ---
    val noseU = (nose.first - eyeCenterX) * ux + (nose.second - eyeCenterY) * uy
    val yawFromNose = (noseU / (faceW * 0.22f)).coerceIn(-0.45f, 0.45f)
    val yawFromEuler = (sin(Math.toRadians(face.rotation.eulerY.toDouble())).toFloat() * 0.6f)
      .coerceIn(-0.45f, 0.45f)
    val yawBias = if (lm?.get(FaceLandmarkType.NOSE_BASE) != null) yawFromNose else yawFromEuler
    // Compress the far cheek slightly and shift anchor smoothly toward the visible profile.
    val leftScale = (1f - maxOf(0f, -yawBias) * 0.28f + maxOf(0f, yawBias) * 0.06f).coerceIn(0.68f, 1.06f)
    val rightScale = (1f - maxOf(0f, yawBias) * 0.28f + maxOf(0f, -yawBias) * 0.06f).coerceIn(0.68f, 1.06f)

    // Eye line sits ~39% below the forehead hairline and ~61% above the chin tip.
    val halfW = faceW * 0.5f
    val halfH = faceH * 0.5f
    val faceCenterU = yawBias * halfW * 0.08f
    val faceCenterV = faceH * 0.11f // midpoint between -0.39*faceH and +0.61*faceH

    fun toFrame(u: Float, v: Float): Pair<Float, Float> {
      val fx = (eyeCenterX + u * ux + v * vx).coerceIn(0f, 1f)
      val fy = (eyeCenterY + u * uy + v * vy).coerceIn(0f, 1f)
      return fx to fy
    }

    val verts = ArrayList<Float>(512)
    val regions = ArrayList<Int>(512)
    val tris = ArrayList<Int>(512)

    fun addVertex(fx: Float, fy: Float, region: Int): Int {
      verts.add(fx.coerceIn(0f, 1f))
      verts.add(fy.coerceIn(0f, 1f))
      verts.add(0f)
      regions.add(region)
      return verts.size / 3 - 1
    }

    fun addOrientedRingWithCenter(
      cu: Float, cv: Float, ru: Float, rv: Float, region: Int, segments: Int,
    ) {
      val start = verts.size / 3
      for (s in 0 until segments) {
        val ang = (s.toFloat() / segments) * 2f * Math.PI.toFloat()
        val (fx, fy) = toFrame(cu + cos(ang) * ru, cv + sin(ang) * rv)
        addVertex(fx, fy, region)
      }
      val (cx, cy) = toFrame(cu, cv)
      val cIdx = addVertex(cx, cy, region)
      for (s in 0 until segments) {
        tris.add(cIdx); tris.add(start + s); tris.add(start + (s + 1) % segments)
      }
    }

    // 1) Full anatomical face boundary contour (forehead arch -> temples -> cheeks -> jaw -> chin).
    val faceSegments = 32
    val boundaryStart = verts.size / 3
    for (s in 0 until faceSegments) {
      val ang = (s.toFloat() / faceSegments) * 2f * Math.PI.toFloat()
      val cosT = cos(ang)
      val sinT = sin(ang) // -1 = hairline, 0 = cheekbone, +1 = chin
      val contourW = if (sinT < 0f) {
        // Forehead & temples: broad rounded arch (never pointy oval).
        0.96f - 0.14f * (sinT * sinT)
      } else {
        // Cheeks -> jawline -> chin: smooth convex jawline taper to chin.
        1.00f - 0.34f * (sinT * sinT)
      }
      val sideScale = if (cosT < 0f) leftScale else rightScale
      val u = faceCenterU + cosT * halfW * contourW * sideScale
      val v = faceCenterV + sinT * halfH
      val (fx, fy) = toFrame(u, v)
      addVertex(fx, fy, RetouchFaceMesh.REGION_FACE_BOUNDARY)
    }
    val (fcx, fcy) = toFrame(faceCenterU, faceCenterV)
    val faceCenterIdx = addVertex(fcx, fcy, RetouchFaceMesh.REGION_FACE_BOUNDARY)
    for (s in 0 until faceSegments) {
      tris.add(faceCenterIdx); tris.add(boundaryStart + s); tris.add(boundaryStart + (s + 1) % faceSegments)
    }

    // Helper: convert frame point back to local (u, v) relative to eyeCenter.
    fun toLocal(fx: Float, fy: Float): Pair<Float, Float> {
      val dx = fx - eyeCenterX; val dy = fy - eyeCenterY
      return (dx * ux + dy * uy) to (dx * vx + dy * vy)
    }

    val (eyeLu, eyeLv) = toLocal(eyeL.first, eyeL.second)
    val (eyeRu, eyeRv) = toLocal(eyeR.first, eyeR.second)
    val (noseU2, noseV2) = toLocal(nose.first, nose.second)
    val (mouthU, mouthV) = toLocal(mouthC.first, mouthC.second)

    val eyeRx = faceW * 0.105f
    // Eyes.
    addOrientedRingWithCenter(eyeLu, eyeLv, eyeRx, eyeRx * 0.55f, RetouchFaceMesh.REGION_EYE, 14)
    addOrientedRingWithCenter(eyeRu, eyeRv, eyeRx, eyeRx * 0.55f, RetouchFaceMesh.REGION_EYE, 14)
    // Eyebrows (bands above each eye).
    addOrientedRingWithCenter(eyeLu, eyeLv - faceH * 0.058f, eyeRx * 1.18f, eyeRx * 0.34f, RetouchFaceMesh.REGION_EYEBROW, 12)
    addOrientedRingWithCenter(eyeRu, eyeRv - faceH * 0.058f, eyeRx * 1.18f, eyeRx * 0.34f, RetouchFaceMesh.REGION_EYEBROW, 12)
    // Nose (base + bridge).
    addOrientedRingWithCenter(noseU2, noseV2, faceW * 0.110f, faceH * 0.044f, RetouchFaceMesh.REGION_NOSE, 12)
    addOrientedRingWithCenter((eyeLu + eyeRu) * 0.5f, noseV2 * 0.5f, faceW * 0.052f, faceH * 0.11f, RetouchFaceMesh.REGION_NOSE, 10)
    // Mouth / lips.
    addOrientedRingWithCenter(mouthU, mouthV, faceW * 0.185f, faceH * 0.048f, RetouchFaceMesh.REGION_MOUTH, 16)
    // Cheeks (covering outer + malar cheek areas).
    addOrientedRingWithCenter(faceCenterU - halfW * 0.52f * leftScale, faceCenterV + faceH * 0.08f, faceW * 0.18f, faceH * 0.15f, RetouchFaceMesh.REGION_CHEEK, 12)
    addOrientedRingWithCenter(faceCenterU + halfW * 0.52f * rightScale, faceCenterV + faceH * 0.08f, faceW * 0.18f, faceH * 0.15f, RetouchFaceMesh.REGION_CHEEK, 12)
    // Forehead / jaw / chin bands.
    addOrientedRingWithCenter(faceCenterU, faceCenterV - faceH * 0.32f, faceW * 0.38f, faceH * 0.14f, RetouchFaceMesh.REGION_FOREHEAD, 14)
    addOrientedRingWithCenter(faceCenterU, faceCenterV + faceH * 0.34f, faceW * 0.30f, faceH * 0.12f, RetouchFaceMesh.REGION_JAW, 14)
    addOrientedRingWithCenter(faceCenterU, faceCenterV + faceH * 0.44f, faceW * 0.15f, faceH * 0.06f, RetouchFaceMesh.REGION_CHIN, 10)

    return RetouchFaceMesh(
      faceKey = faceKey,
      meshTrackId = face.trackId.value,
      vertices = verts.toFloatArray(),
      regionIds = regions.toIntArray(),
      triangles = tris.toIntArray(),
      bounds = floatArrayOf(b.left, b.top, b.right, b.bottom),
      confidence = face.confidence,
      timestampUs = face.timestampUs,
      isApproximate = true,
    )
  }
}
