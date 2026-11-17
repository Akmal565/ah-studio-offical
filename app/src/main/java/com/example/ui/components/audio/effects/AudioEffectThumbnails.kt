package com.example.ui.components.audio.effects

import android.graphics.Bitmap
import com.ahstudio.audio.master.effects.AudioEffectParameters
import com.ahstudio.audio.master.effects.AudioEffectPreset
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * AUDIO EFFECTS — real preset thumbnails.
 * =======================================
 *
 * A card's picture is not decoration and not a stock icon: it is a plot of the **actual processing**
 * the preset performs, computed from the same [AudioEffectParameters] the DSP runs.
 *
 *  1. The frequency response is measured by pushing white noise through a real chain made of this
 *     preset's biquads (peak/shelf/cut sections), so a +3 dB 3 kHz bell really draws a +3 dB bell at
 *     3 kHz, and a telephone band-pass really draws a band-pass.
 *  2. Space and colour are drawn from the preset's own parameters: the echo/chorus/reverb tail, the
 *     tremolo and ring-modulation wobble, and the saturation/bit-crush harmonic lift.
 *  3. Character voices also draw their pitch offset (the curve moves up or down) and their formant
 *     shift (a marker on the frequency axis), which is exactly what those presets change.
 *
 * Thumbnails are generated once, on first request, and cached in memory keyed by preset id; the
 * bitmaps are small (a card-sized gradient plot), immutable, and shared between recompositions, so
 * scrolling the 20-card grid never re-renders a plot.
 */
object AudioEffectThumbnails {

  private const val WIDTH = 168
  private const val HEIGHT = 84
  private val cache = ConcurrentHashMap<String, Bitmap>()

  /** Plot of [preset]'s real processing; generated on first call and cached afterwards. */
  fun thumbnail(preset: AudioEffectPreset): Bitmap =
    cache.getOrPut(preset.id) { render(preset.parameters) }

  /** True once the plot exists (the UI uses this to keep the first frame cheap). */
  fun isCached(presetId: String): Boolean = cache.containsKey(presetId)

  fun clearCache() = cache.clear()

  /** Visible for the tests: the measured response of the preset's EQ, in dB per pixel column. */
  fun responseCurveDb(parameters: AudioEffectParameters, columns: Int = WIDTH): FloatArray {
    val sampleRate = 48000
    val frequencies = FloatArray(columns) { i ->
      // Log-spaced 40 Hz … 16 kHz, which is the band a voice actually occupies.
      40f * (16000f / 40f).pow(i.toFloat() / (columns - 1).coerceAtLeast(1))
    }
    // The DSP package exposes its own measurement helper, so the plot cannot disagree with the
    // filter the chain actually builds.
    return com.ahstudio.audio.master.effects.AudioEffectResponse.curveDb(parameters, frequencies, sampleRate)
  }

  private fun render(p: AudioEffectParameters): Bitmap {
    val curve = responseCurveDb(p)
    val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    val pixels = IntArray(WIDTH * HEIGHT)
    val isCharacter = abs(p.pitchSemitones) > 0.01f || abs(p.formantRatio - 1f) > 0.01f
    val accent = when {
      isCharacter -> intArrayOf(0x28, 0x22, 0x6B) // deep indigo for voice characters
      p.noiseReduction > 0f || p.gate != null -> intArrayOf(0x18, 0x4A, 0x4A) // teal for cleanup
      p.reverb != null || p.echo != null -> intArrayOf(0x3A, 0x22, 0x54) // violet for space
      else -> intArrayOf(0x12, 0x2C, 0x4A) // navy for tonal filters
    }
    val trace = intArrayOf(0x38, 0xBD, 0xF8)
    val marker = intArrayOf(0xF4, 0x72, 0xB6)

    // Background: vertical gradient + faint log-frequency grid, so the plot reads as an EQ display.
    for (y in 0 until HEIGHT) {
      val t = y.toFloat() / (HEIGHT - 1)
      val r = (accent[0] * (1f - t * 0.55f)).toInt().coerceIn(0, 255)
      val g = (accent[1] * (1f - t * 0.45f)).toInt().coerceIn(0, 255)
      val b = (accent[2] * (1f - t * 0.25f)).toInt().coerceIn(0, 255)
      val color = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
      for (x in 0 until WIDTH) pixels[y * WIDTH + x] = color
    }
    for (x in 0 until WIDTH step (WIDTH / 8)) {
      for (y in 0 until HEIGHT) {
        val c = pixels[y * WIDTH + x]
        pixels[y * WIDTH + x] = blend(c, 0xFFFFFF, 0.07f)
      }
    }
    for (y in intArrayOf(HEIGHT / 4, HEIGHT / 2, (HEIGHT * 3) / 4)) {
      for (x in 0 until WIDTH) pixels[y * WIDTH + x] = blend(pixels[y * WIDTH + x], 0xFFFFFF, 0.06f)
    }

    // The response trace: 0 dB sits on the middle line, ±18 dB spans the plot.
    fun yFor(db: Float): Int {
      val normalized = (db.coerceIn(-18f, 18f) / 18f)
      return ((HEIGHT / 2) - normalized * (HEIGHT / 2 - 6)).toInt().coerceIn(1, HEIGHT - 2)
    }
    var previousY = yFor(curve[0])
    for (x in 0 until WIDTH) {
      val y = yFor(curve[min(x, curve.size - 1)])
      val lo = min(previousY, y)
      val hi = maxOf(previousY, y)
      for (yy in lo..hi) {
        pixels[yy * WIDTH + x] = blend(pixels[yy * WIDTH + x], rgb(trace), 0.95f)
        if (yy + 1 < HEIGHT) pixels[(yy + 1) * WIDTH + x] = blend(pixels[(yy + 1) * WIDTH + x], rgb(trace), 0.35f)
        if (yy - 1 >= 0) pixels[(yy - 1) * WIDTH + x] = blend(pixels[(yy - 1) * WIDTH + x], rgb(trace), 0.35f)
      }
      previousY = y
    }
    // Fill under the trace, so a boost reads as a solid shape (the "spectrum" of the card).
    for (x in 0 until WIDTH) {
      val y = yFor(curve[min(x, curve.size - 1)])
      for (yy in y until HEIGHT) {
        pixels[yy * WIDTH + x] = blend(pixels[yy * WIDTH + x], rgb(trace), 0.12f)
      }
    }

    // Space: the echo/chorus tail as decaying blips along the bottom.
    val tailMs = (p.echo?.let { it.delayMs * 3 } ?: 0f) + (p.reverb?.let { it.preDelayMs + it.roomSize * 1400f } ?: 0f)
    if (tailMs > 1f) {
      var t = 0f
      var blip = 0
      while (t < min(tailMs, 2000f) && blip < 9) {
        val x = ((t / 2000f) * (WIDTH - 6)).toInt() + 3
        val amp = (1f - t / min(tailMs, 2000f)) * (HEIGHT.toFloat() * 0.30f)
        for (yy in 0 until amp.toInt().coerceIn(1, HEIGHT - 3)) {
          val y = HEIGHT - 2 - yy
          pixels[y * WIDTH + x] = blend(pixels[y * WIDTH + x], rgb(trace), 0.55f)
        }
        t += (p.echo?.delayMs ?: (p.reverb?.preDelayMs?.plus(60f) ?: 200f)) + 24f
        blip++
      }
    }
    // Movement: a tremolo / ring-modulation waveform drawn across the middle right of the plot.
    if (p.tremoloDepth > 0.01f || p.ringModDepth > 0.01f) {
      val cycles = if (p.ringModDepth > 0.01f) 6f else 3f
      for (x in 0 until WIDTH) {
        val phase = (x.toFloat() / WIDTH) * cycles * 2f * Math.PI.toFloat()
        val y = (HEIGHT * 0.72f + sin(phase) * HEIGHT * 0.12f).toInt().coerceIn(1, HEIGHT - 2)
        pixels[y * WIDTH + x] = blend(pixels[y * WIDTH + x], rgb(marker), 0.85f)
      }
    }
    // Character: pitch offset as a vertical slope, formant shift as a marker on the axis.
    if (abs(p.pitchSemitones) > 0.01f) {
      val normalized = (p.pitchSemitones / 12f).coerceIn(-1f, 1f)
      val y = ((HEIGHT / 2) - normalized * (HEIGHT / 2 - 8)).toInt().coerceIn(1, HEIGHT - 2)
      for (x in 0 until WIDTH) {
        for (thickness in 0..1) {
          val yy = (y + thickness).coerceIn(0, HEIGHT - 1)
          pixels[yy * WIDTH + x] = blend(pixels[yy * WIDTH + x], rgb(marker), 0.55f - thickness * 0.25f)
        }
      }
    }
    if (abs(p.formantRatio - 1f) > 0.01f) {
      val hz = (700f * p.formantRatio).coerceIn(60f, 15000f)
      val x = ((ln((hz / 40f).toDouble()) / ln(16000.0 / 40.0)) * (WIDTH - 1)).toInt().coerceIn(0, WIDTH - 1)
      for (yy in 0 until HEIGHT) pixels[yy * WIDTH + x] = blend(pixels[yy * WIDTH + x], rgb(marker), 0.7f)
    }
    bitmap.setPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
    return bitmap
  }

  private fun rgb(c: IntArray) = (0xFF shl 24) or (c[0] shl 16) or (c[1] shl 8) or c[2]

  private fun blend(base: Int, over: Int, amount: Float): Int {
    val a = amount.coerceIn(0f, 1f)
    val br = (base shr 16) and 0xFF
    val bg = (base shr 8) and 0xFF
    val bb = base and 0xFF
    val or = (over shr 16) and 0xFF
    val og = (over shr 8) and 0xFF
    val ob = over and 0xFF
    val r = (br + (or - br) * a).toInt().coerceIn(0, 255)
    val g = (bg + (og - bg) * a).toInt().coerceIn(0, 255)
    val b = (bb + (ob - bb) * a).toInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
  }
}
