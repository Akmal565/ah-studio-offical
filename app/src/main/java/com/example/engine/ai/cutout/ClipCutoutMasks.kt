package com.example.engine.ai.cutout

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max

/**
 * Writes and reads the matte of a persistent (clip-level) still-image cutout.
 *
 * The live preview path reads back the clip's COMPOSITED texture and segments that, so its matte is
 * already in viewport space. A clip-level matte must instead come from — and later be applied to —
 * the SOURCE picture, because a still image is drawn by a matrix the export and the preview
 * evaluate independently (fit, crop scale, keyframes, rotation, mirroring). This object is the only
 * place that converts between the two, and it deliberately contains no Android-GL state:
 *
 *  - [writeMatte] takes the real source bitmap and the real `srcRect` the clip draws, runs the
 *    existing on-device segmenter ([SubjectMaskWorker.segmentTopDown] / `applyForeground`), and
 *    writes exactly the two files the renderer needs: the upright source picture the segmenter saw,
 *    and its matte in the *source UV space of the clip rectangle* (top-down rows).
 *  - [readMatteForViewport] turns that stored matte back into a viewport-space mask: it resamples
 *    `matte(pictureUV)` over the quad rect the compositor computed, filling 0 outside the picture.
 *    That is the exact equivalent of "the mask lives in the texture's own UV space", which is what
 *    makes the shader's `uMaskShift == 0` case well defined for a static picture.
 *
 * Both directions are pure array maths after the decode, so the JVM tests can drive them with
 * synthetic pictures and assert pixel positions (a marker square stays a marker square, nothing is
 * rotated, nothing is mirrored, nothing lands outside the picture).
 */
object ClipCutoutMasks {

  /** Tolerance for the picture's own edges when mapping a frame pixel into the stored matte. */
  private const val EDGE_EPSILON = 1e-4f

  /** The current segmenter's identity, stored in the record. Never invented: reported by the worker. */
  fun modelIdentity(): Pair<String, String> {
    val info = SubjectMaskWorker.modelInfo()
    return info.first to info.second
  }

  /**
   * = 1 + 0 * x + 0 * y for the segmenter: the matte is produced in the SOURCE picture's own
   * orientation. There is no per-frame rotation to undo (the source does not move), which is why a
   * still-image matte can never be pushed along swapped axes.
   */
  const val SOURCE_ROTATION_DEG = 0

  /**
   * Segments [source] and stores the matte for [record].
   *
   * @param source the clip's source picture, already decoded (owned by the caller)
   * @param record the record to fill (matteFileName / analysisWidth / analysisHeight / clipId set)
   * @param context the app context for storage
   * @return the record with [CutoutProcessState.READY] and its real byte length, or a record with
   *   [CutoutProcessState.UNAVAILABLE] and a human-readable [ClipCutoutRecord.failure].
   */
  fun processSource(
    context: android.content.Context,
    clipId: String,
    source: Bitmap,
    record: ClipCutoutRecord,
    params: BgRemoveParams,
    sourceSignature: String,
  ): ClipCutoutRecord {
    val aspect = if (source.height > 0) source.width.toFloat() / source.height.toFloat() else 1f
    val (aw, ah) = ClipCutoutEngine.analysisSize(aspect)
    // Segment at the ANALYSIS resolution: this is what the live path does too (a 384 px readback),
    // so the matte's edge detail is identical and the stored file stays tiny.
    val small = if (source.width == aw && source.height == ah) {
      source
    } else {
      Bitmap.createScaledBitmap(source, aw, ah, true)
    }
    return try {
      val topDown = SubjectMaskWorker.segmentTopDown(small)
      if (topDown == null || topDown.size < aw * ah) {
        // Report the worker's real reason (model missing, timeout, empty mask) - never a guess.
        val reason = SubjectMaskWorker.lastFailure
          ?: "The on-device subject segmenter returned no mask for this image."
        record.copy(
          clipId = clipId,
          analysisWidth = aw,
          analysisHeight = ah,
          state = CutoutProcessState.UNAVAILABLE,
          failure = reason,
          attempts = record.attempts + 1,
          processedAtMs = System.currentTimeMillis(),
        )
      } else {
        val matte = topDown.copyOf(aw * ah)
        // Sanity: a constant-255 mask means the model classified the whole frame as foreground, so
        // "removal" would silently do nothing. Report that instead of storing a no-op matte.
        if (matte.all { (it.toInt() and 0xFF) >= 250 }) {
          record.copy(
            clipId = clipId,
            analysisWidth = aw,
            analysisHeight = ah,
            state = CutoutProcessState.UNAVAILABLE,
            failure = "The segmenter found no subject in this image (the whole frame was classified " +
              "as foreground), so no background can be removed.",
            attempts = record.attempts + 1,
            processedAtMs = System.currentTimeMillis(),
          )
        } else {
          val (modelId, modelVersion) = modelIdentity()
          val complete = record.copy(
            clipId = clipId,
            analysisWidth = aw,
            analysisHeight = ah,
            sourceSignature = sourceSignature,
            paramsSignature = ClipCutoutSignature.params(params),
            modelId = modelId,
            modelVersion = modelVersion,
            engineVersion = ClipCutoutEngine.VERSION,
          )
          val written = ClipCutoutStore.writeMatte(context, complete, matte)
          val stored = if (written > 0) ClipCutoutStore.readBlobMeta(context, complete.matteFileName) else null
          if (written <= 0 || stored == null) {
            complete.copy(
              state = CutoutProcessState.UNAVAILABLE,
              failure = "The processed mask could not be saved to app storage.",
              attempts = record.attempts + 1,
            )
          } else {
            complete.copy(
              state = CutoutProcessState.READY,
              byteLength = written,
              magic = ClipCutoutStore.magicOf(context, complete.matteFileName),
              failure = null,
              attempts = 0,
              processedAtMs = System.currentTimeMillis(),
            )
          }
        }
      }
    } finally {
      if (small !== source && !small.isRecycled) small.recycle()
    }
  }

  /**
   * Where the picture sits on screen, as the affine that maps FRAME quad UV to PICTURE UV.
   *
   * Derived from the real per-frame matrix the compositor draws the clip with, so it is exact for
   * every placement the editor can produce — fit, crop scale, keyframe zoom / position, rotation,
   * mirroring on one or both axes — instead of a rect plus an "is it mirrored?" guess. A rect cannot
   * express a rotated or transposed picture at all, and a sign test on the fit conflates a 90 degree
   * rotation with a mirror, which would put the silhouette on the wrong pixels.
   *
   * The compositor draws the clip's texture over a unit quad and carries the fit / scale / rotation
   * in [mvp], so picture UV `(0,0)` is the quad's `(-1,-1)` corner mapped through [mvp]. The basis
   * vectors from that corner to its neighbours give the linear part of the quad-to-frame map; its
   * inverse is frame-to-picture, which is what the resampler needs.
   *
   * Returns `[m00, m01, m02, m10, m11, m12]` with
   * `u = m00*frameU + m01*frameV + m02`, `v = m10*frameU + m11*frameV + m12`,
   * where `frameV` counts from the BOTTOM of the frame (GL / quad space, matching the shader's
   * `vUv`). Null when the matrix is degenerate or not finite.
   */
  fun placementOf(mvp: FloatArray, fitX: Float = 1f, fitY: Float = 1f): FloatArray? {
    val p00 = ClipCutoutCanvas.transform(mvp, -fitX, -fitY)
    val p10 = ClipCutoutCanvas.transform(mvp, fitX, -fitY)
    val p01 = ClipCutoutCanvas.transform(mvp, -fitX, fitY)
    if (!p00[0].isFinite() || !p00[1].isFinite()) return null
    if (!p10[0].isFinite() || !p10[1].isFinite()) return null
    if (!p01[0].isFinite() || !p01[1].isFinite()) return null
    // NDC (-1..1) to frame UV (0..1), the space the cutout shader samples in.
    val ox = (p00[0] + 1f) * 0.5f
    val oy = (p00[1] + 1f) * 0.5f
    val aux = (p10[0] + 1f) * 0.5f - ox
    val auy = (p10[1] + 1f) * 0.5f - oy
    val avx = (p01[0] + 1f) * 0.5f - ox
    val avy = (p01[1] + 1f) * 0.5f - oy
    val det = aux * avy - auy * avx
    if (!det.isFinite() || abs(det) < 1e-6f) return null
    val i00 = avy / det
    val i01 = -avx / det
    val i10 = -auy / det
    val i11 = aux / det
    return floatArrayOf(
      i00, i01, -(i00 * ox + i01 * oy),
      i10, i11, -(i10 * ox + i11 * oy),
    )
  }

  /**
   * True when [placement] leaves the picture covering the whole frame (nothing to mask off and no
   * resample ordering to worry about).
   */
  fun fillsFrame(placement: FloatArray?): Boolean {
    if (placement == null || placement.size < 6) return false
    val t = 1e-3f
    return abs(placement[0] - 1f) <= t && abs(placement[1]) <= t && abs(placement[2]) <= t &&
      abs(placement[3]) <= t && abs(placement[4] - 1f) <= t && abs(placement[5]) <= t
  }

  /**
   * Resamples a stored SOURCE-space matte into a VIEWPORT-space mask.
   *
   * [alpha] is the stored matte, [mw] x [mh], TOP-DOWN (row 0 is the top of the picture) — exactly
   * what [SubjectMaskWorker.segmentTopDown] produces and what [ClipCutoutStore] persists.
   *
   * The returned buffer is the one the cutout pass uploads with `glTexImage2D`, so it is indexed
   * BOTTOM-UP: row 0 is the bottom of the frame. That matches the per-frame segmenter (which flips
   * its rows before upload) and the shader (which samples `uv.y == 0` at the bottom of the quad).
   *
   * [placement] is [placementOf]'s frame-to-picture affine. Every destination pixel is mapped into
   * the picture with it, so a scaled, moved, rotated or mirrored picture samples the matte exactly
   * where its pixels are. Outside the picture the mask is 0 (transparent), never 1, so a picture
   * that does not fill the frame cannot punch a hole in the rest of the composition.
   *
   * A null / degenerate placement yields an all-zero mask (nothing is cut) instead of an exception
   * or a matte smeared over the wrong part of the frame.
   */
  fun readMatteForViewport(
    alpha: ByteArray,
    mw: Int,
    mh: Int,
    placement: FloatArray?,
    viewportWidth: Int,
    viewportHeight: Int,
    out: ByteArray? = null,
  ): ByteArray? {
    if (mw <= 0 || mh <= 0 || alpha.size < mw * mh || viewportWidth <= 0 || viewportHeight <= 0) return null
    val need = viewportWidth * viewportHeight
    val dst = if (out != null && out.size >= need) out else ByteArray(need)
    java.util.Arrays.fill(dst, 0, need, 0)
    if (placement == null || placement.size < 6) return dst
    val m00 = placement[0]
    val m01 = placement[1]
    val m02 = placement[2]
    val m10 = placement[3]
    val m11 = placement[4]
    val m12 = placement[5]
    if (!m00.isFinite() || !m01.isFinite() || !m02.isFinite()) return dst
    if (!m10.isFinite() || !m11.isFinite() || !m12.isFinite()) return dst
    for (y in 0 until viewportHeight) {
      // Row y of the uploaded buffer counts from the BOTTOM of the frame (see the kdoc).
      val frameV = (y + 0.5f) / viewportHeight.toFloat()
      // Row-constant parts of `u = m00*frameU + m01*frameV + m02` and
      // `v = m10*frameU + m11*frameV + m12`. Both still vary along the row: a ROTATED picture makes
      // the picture's v depend on the frame's x, so nothing is assumed constant across x.
      val uRow = m01 * frameV + m02
      val vRow = m11 * frameV + m12
      val rowBase = y * viewportWidth
      for (x in 0 until viewportWidth) {
        val frameU = (x + 0.5f) / viewportWidth.toFloat()
        val u = m00 * frameU + uRow
        if (u < -EDGE_EPSILON || u > 1f + EDGE_EPSILON) continue
        val v = m10 * frameU + vRow
        if (v < -EDGE_EPSILON || v > 1f + EDGE_EPSILON) continue
        // The stored matte is top-down: the picture's v = 1 edge is its row 0.
        val my = floor((1f - v.coerceIn(0f, 1f)) * mh).toInt().coerceIn(0, mh - 1)
        val mx = floor(u.coerceIn(0f, 1f) * mw).toInt().coerceIn(0, mw - 1)
        dst[rowBase + x] = alpha[my * mw + mx]
      }
    }
    return dst
  }

  /**
   * Maps a viewport-normalised brush stroke to the matte's own pixel space.
   *
   * The brush is captured in frame-normalised coordinates. For a viewport-space matte (per-frame
   * video path) the shader maps them with `uv * uMaskTexel`; for a source-space matte the stroke has
   * to be moved through the same picture rect first, exactly the inverse of
   * [readMatteForViewport]. A point outside the picture cannot paint anything and is dropped by
   * [CutoutBrushStroke.sanitize]'s clamp only if it stays meaningful, so the whole stroke is
   * rejected when the picture is degenerate.
   */
  fun brushToMatteSpace(
    strokes: List<CutoutBrushStroke>,
    placement: FloatArray?,
    viewportAspect: Float,
  ): List<CutoutBrushStroke> {
    if (strokes.isEmpty()) return strokes
    if (placement == null || placement.size < 6) return emptyList()
    // `placement` maps frame UV -> picture UV, which is exactly the space the stored matte (and the
    // brush overlay built from it) lives in. Brush points are captured in frame UV (top-down), and
    // so are matte rows, so no row flip is involved on either side.
    val m00 = placement[0]
    val m01 = placement[1]
    val m02 = placement[2]
    val m10 = placement[3]
    val m11 = placement[4]
    val m12 = placement[5]
    // A stroke's radius is a fraction of the frame width; inside the picture it covers more of the
    // matte the smaller the picture is on screen.
    val scale = max(abs(m00), abs(m01)).coerceAtLeast(1e-3f) * max(viewportAspect, 1e-3f)
    return strokes.map { s ->
      val pts = ArrayList<Float>(s.points.size)
      var i = 0
      while (i + 1 < s.points.size) {
        val fx = s.points[i]
        val fy = s.points[i + 1]
        val u = m00 * fx + m01 * fy + m02
        val v = m10 * fx + m11 * fy + m12
        pts.add(u.coerceIn(0f, 1f))
        pts.add(v.coerceIn(0f, 1f))
        i += 2
      }
      CutoutBrushStroke(
        points = pts,
        radius = (s.radius * scale).coerceIn(0.005f, 0.5f),
        erase = s.erase,
      )
    }.filter { it.points.size >= 2 && it.points.all { p -> p.isFinite() } }
  }

  // -------------------------------------------------------------------------------------------
  // Diagnostics / helpers
  // -------------------------------------------------------------------------------------------

  /** Cheap, portable digest used to compare two masks in tests and logs. */
  fun digest(bytes: ByteArray): Int {
    var h = 1
    for (b in bytes) h = 31 * h + b
    return h
  }

  /**
   * Visual orientation check used by the tests: returns the centroid (fx, fy in 0..1, top-down) of
   * the pixels above [threshold]. A mask that was accidentally flipped or transposed moves its
   * centroid to the mirrored position, which is exactly the regression this pins.
   */
  fun centroid(alpha: ByteArray, w: Int, h: Int, threshold: Int = 128): Pair<Float, Float>? {
    if (w <= 0 || h <= 0 || alpha.size < w * h) return null
    var sumX = 0.0
    var sumY = 0.0
    var n = 0
    for (y in 0 until h) for (x in 0 until w) {
      if ((alpha[y * w + x].toInt() and 0xFF) >= threshold) {
        sumX += x
        sumY += y
        n++
      }
    }
    if (n == 0) return null
    return Pair((sumX / n / w).toFloat(), (sumY / n / h).toFloat())
  }

  /** Coverage of the matte (fraction of pixels classified as subject). */
  fun coverage(alpha: ByteArray, threshold: Int = 128): Float {
    if (alpha.isEmpty()) return 0f
    var n = 0
    for (b in alpha) if ((b.toInt() and 0xFF) >= threshold) n++
    return n.toFloat() / alpha.size
  }

  /** True when [a] and [b] differ by at most [tolerance] bytes at every pixel. */
  fun similar(a: ByteArray, b: ByteArray, tolerance: Int): Boolean {
    if (a.size != b.size) return false
    for (i in a.indices) if (abs(((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))) > tolerance) return false
    return true
  }

  /** Writes a matte as a PNG matte image (gray), for device-test evidence only. */
  fun toMatteBitmap(alpha: ByteArray, w: Int, h: Int): Bitmap {
    val px = IntArray(w * h)
    for (i in px.indices) {
      val v = if (i < alpha.size) alpha[i].toInt() and 0xFF else 0
      px[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }
    return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
  }

  /** Debug helper: encodes to PNG bytes without touching app storage. */
  fun toPng(alpha: ByteArray, w: Int, h: Int): ByteArray {
    val out = ByteArrayOutputStream()
    toMatteBitmap(alpha, w, h).compress(Bitmap.CompressFormat.PNG, 100, out)
    return out.toByteArray()
  }
}
