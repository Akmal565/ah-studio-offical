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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Honest, reproducible visual evidence for the face-circle mask fix (device report: retouch
 * rendered a circular blur blob over the face/head). Renders with the REAL compiled engine
 * classes - the same pure-Kotlin mesh builder and mask baker the device runs:
 *
 *  1. retouch_mask_geometry_old_vs_new.png - the OLD box-inscribed ellipse vs the NEW
 *     landmark-conforming oval + feature regions, over the detection box;
 *  2. retouch_skin_mask_feathered_256.png - the baked skin mask (tex1.R): feathered gradient,
 *     face-conforming, never a binary circle;
 *  3. retouch_light_gate_old_vs_new.png - the OLD light-pass gate (elliptical disc, radii
 *     0.75 x bounds + 0.55 floor) vs the NEW semantic foundation gate (tex2.A).
 *
 * Pure JVM (javax.imageio) - no Android graphics, no GPU. The files land in docs/evidence so
 * the artifacts can be committed next to the fix.
 */
class RetouchMaskEvidenceRenderingTest {

  @Test
  fun rendersMaskEvidenceArtifacts() {
    // Gradle runs tests with the module dir as cwd; resolve the repo root (settings.gradle.kts).
    var root = File(System.getProperty("user.dir"))
    while (root.parentFile != null && !File(root, "settings.gradle.kts").exists()) root = root.parentFile
    val outDir = File(root, "docs/evidence").apply { mkdirs() }

    // A face whose ML Kit box is far larger than the face (hair/ear margin), with real landmarks.
    val bl = 0.25f; val bt = 0.15f; val br = 0.75f; val bb = 0.85f
    val face = TrackedFace(
      trackId = FaceTrackId(2), detectorTrackId = 2, timestampUs = 0L,
      bounds = FaceBounds(bl, bt, br, bb),
      rotation = FaceRotation(0f, 0f, 0f),
      landmarks = FaceLandmarks(
        mapOf(
          FaceLandmarkType.LEFT_EYE to Vec2(0.42f, 0.45f),
          FaceLandmarkType.RIGHT_EYE to Vec2(0.58f, 0.45f),
          FaceLandmarkType.NOSE_BASE to Vec2(0.50f, 0.56f),
          FaceLandmarkType.LEFT_CHEEK to Vec2(0.38f, 0.58f),
          FaceLandmarkType.RIGHT_CHEEK to Vec2(0.62f, 0.58f),
          FaceLandmarkType.MOUTH_LEFT to Vec2(0.45f, 0.68f),
          FaceLandmarkType.MOUTH_RIGHT to Vec2(0.55f, 0.68f),
          FaceLandmarkType.MOUTH_BOTTOM to Vec2(0.50f, 0.70f),
        )
      ),
      classification = null, confidence = 0.95f, state = FaceTrackState.DETECTED,
      interOcular = 0.16f,
    )

    val mesh = RetouchFallbackMesh.fromTrackedFace(face, "face_1")
    val bake = RetouchMaskBaker.bake(mesh, 256, 42L)
    val S = 640

    // ---- Panel A: geometry (old box ellipse vs new landmark oval) ------------------------
    val geo = BufferedImage(S, S, BufferedImage.TYPE_INT_RGB)
    val g = geo.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.color = Color(24, 26, 32); g.fillRect(0, 0, S, S)
    g.color = Color(120, 130, 150); g.stroke = BasicStroke(2f)
    g.drawRect((bl * S).toInt(), (bt * S).toInt(), ((br - bl) * S).toInt(), ((bb - bt) * S).toInt())
    g.font = Font("Monospaced", Font.PLAIN, 12)
    g.drawString("ML Kit detection box (hair/ear margin)", (bl * S).toInt() + 4, (bt * S).toInt() - 6)
    g.color = Color(235, 80, 80); g.stroke = BasicStroke(3f)
    g.draw(Ellipse2D.Float((bl * S).toInt().toFloat(), (bt * S).toInt().toFloat(), ((br - bl) * S).toFloat(), ((bb - bt) * S).toFloat()))
    g.drawString("OLD mask: box-inscribed ellipse (the circle blob)", 12, 22)
    wire(g, mesh, RetouchFaceMesh.REGION_FACE_BOUNDARY, S, Color(80, 220, 140), 3f)
    wire(g, mesh, RetouchFaceMesh.REGION_EYE, S, Color(90, 180, 255), 1.6f)
    wire(g, mesh, RetouchFaceMesh.REGION_EYEBROW, S, Color(170, 140, 255), 1.4f)
    wire(g, mesh, RetouchFaceMesh.REGION_MOUTH, S, Color(255, 150, 170), 1.6f)
    wire(g, mesh, RetouchFaceMesh.REGION_NOSE, S, Color(255, 210, 120), 1.4f)
    g.color = Color(80, 220, 140)
    g.drawString("NEW mask: landmark-conforming oval + feature regions", 12, S - 14)
    g.dispose()
    ImageIO.write(geo, "png", File(outDir, "retouch_mask_geometry_old_vs_new.png"))

    // ---- Panel B: the baked skin mask (tex1.R), feathered gradient -----------------------
    val mask = BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB)
    for (y in 0 until 256) for (x in 0 until 256) {
      val v = (bake.tex1[(y * 256 + x) * 4].toInt() and 0xFF)
      mask.setRGB(x, y, Color(v, v, v).rgb)
    }
    var mid = 0; var max = 0
    var i = 0
    while (i < bake.tex1.size) {
      val v = bake.tex1[i].toInt() and 0xFF
      if (v > max) max = v
      if (v in 30..225) mid++
      i += 4
    }
    val g2 = mask.createGraphics()
    g2.color = Color(80, 220, 140); g2.font = Font("Monospaced", Font.PLAIN, 12)
    g2.drawString("skin mask tex1.R  peak=$max  feather pixels=$mid", 8, 16)
    g2.dispose()
    ImageIO.write(mask, "png", File(outDir, "retouch_skin_mask_feathered_256.png"))
    assertTrue("skin mask must reach full opacity (peak=$max)", max >= 240)
    assertTrue("skin mask edge must be a feathered gradient (mid=$mid)", mid > 40)

    // ---- Panel C: light-pass gate old vs new ---------------------------------------------
    val gate = BufferedImage(S, S, BufferedImage.TYPE_INT_RGB)
    val g3 = gate.createGraphics()
    g3.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g3.color = Color(18, 18, 22); g3.fillRect(0, 0, S, S)
    g3.dispose()
    val half = S / 2
    val cx = (bl + br) * 0.5f; val cy = (bt + bb) * 0.5f
    val rx = (br - bl) * 0.75f; val ry = (bb - bt) * 0.75f
    for (y in 0 until S) for (x in 0 until half) {
      val nx = (x / S.toFloat() - cx) / rx; val ny = (y / S.toFloat() - cy) / ry
      val d = kotlin.math.sqrt(nx * nx + ny * ny)
      val m = 1f - smooth(0.8f, 1.16f, d)
      if (m > 0.004f) {
        val a = m * 0.55f // the 0.55 floor - the whole disc brightened
        lift(gate, x, y, a)
      }
    }
    val g4 = gate.createGraphics()
    g4.color = Color(235, 80, 80)
    g4.draw(Ellipse2D.Float(((cx - rx) * S).toFloat(), ((cy - ry) * S).toFloat(), (2 * rx * S).toFloat(), (2 * ry * S).toFloat()))
    g4.font = Font("Monospaced", Font.PLAIN, 12)
    g4.drawString("OLD light gate: ellipse disc (visible circle)", 10, 22)
    g4.color = Color(80, 220, 140)
    g4.drawLine(half, 0, half, S)
    g4.drawString("NEW light gate: semantic foundation mask (face-only)", half + 10, 22)
    g4.dispose()
    for (y in 0 until S) for (x in half until S) {
      val mx = ((x / S.toFloat()) * 255f).toInt().coerceAtMost(255)
      val my = ((y / S.toFloat()) * 255f).toInt().coerceAtMost(255)
      val a = (bake.tex2[(my * 256 + mx) * 4 + 3].toInt() and 0xFF) / 255f
      if (a > 0.004f) lift(gate, x, y, a)
    }
    ImageIO.write(gate, "png", File(outDir, "retouch_light_gate_old_vs_new.png"))

    // Oval extent (same assertion as RetouchEngineTest, printed for the evidence record).
    var minX = 1f; var maxX = 0f; var sum = 0f; var n = 0
    for (v in 0 until mesh.vertexCount) {
      if (mesh.regionOf(v) != RetouchFaceMesh.REGION_FACE_BOUNDARY) continue
      minX = minOf(minX, mesh.vx(v)); maxX = maxOf(maxX, mesh.vx(v)); sum += mesh.vx(v); n++
    }
    assertTrue(n > 0)
    println("evidence: NEW oval extent=${maxX - minX} (box width=0.5) center=${sum / n}; feather pixels=$mid")
  }

  private fun lift(img: BufferedImage, x: Int, y: Int, a: Float) {
    val base = img.getRGB(x, y)
    val r = (((base shr 16) and 0xFF) + 90 * a).toInt().coerceAtMost(255)
    val gg = (((base shr 8) and 0xFF) + 80 * a).toInt().coerceAtMost(255)
    val b = ((base and 0xFF) + 70 * a).toInt().coerceAtMost(255)
    img.setRGB(x, y, (r shl 16) or (gg shl 8) or b)
  }

  private fun smooth(e0: Float, e1: Float, x: Float): Float {
    val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
  }

  private fun wire(g: Graphics2D, mesh: RetouchFaceMesh, region: Int, S: Int, c: Color, w: Float) {
    g.color = c; g.stroke = BasicStroke(w)
    val path = Path2D.Float()
    val tris = mesh.trianglesOfRegion(region)
    var t = 0
    while (t + 2 < tris.size) {
      val a = tris[t]; val b = tris[t + 1]; val c2 = tris[t + 2]
      path.moveTo(mesh.vx(a) * S, mesh.vy(a) * S)
      path.lineTo(mesh.vx(b) * S, mesh.vy(b) * S)
      path.lineTo(mesh.vx(c2) * S, mesh.vy(c2) * S)
      path.closePath()
      t += 3
    }
    g.draw(path)
  }
}
