package com.example.ui.components.audio.effects

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.ahstudio.audio.master.effects.AudioEffectPreset
import com.example.R
import java.util.concurrent.ConcurrentHashMap

/**
 * AUDIO EFFECTS — professional preset art (visual thumbnails).
 * ==========================================================
 *
 * Every preset of the catalog ships with its own unique illustrated thumbnail — a character
 * portrait for the Character Voice tab and a recognizable object/environment illustration for
 * the Audio Filters tab — stored as optimized WebP drawables in `res/drawable-nodpi/`
 * (40 assets, ~342 KB total; `nodpi` = no density scaling, so decoding is deterministic
 * across devices and the same 256 px file serves every bucket).
 *
 * The procedural waveform renderer in [AudioEffectThumbnails] remains as the FALLBACK for any
 * preset id without bundled art (defensive: unknown ids never render a blank card), but every
 * shipped preset is mapped here, so the waveform is never the primary visual.
 *
 * Loading contract (performance):
 *  - decode happens OFF the main thread (the panel already calls from `Dispatchers.Default`);
 *  - bitmaps are decoded once per preset id and cached forever in [cache] (immutable, shared
 *    between recompositions — scrolling the 40-card grid never re-decodes);
 *  - decode downsamples to [TARGET_PX] square via `inSampleSize`, then center-crops to exactly
 *    [TARGET_PX] × [TARGET_PX], so the card draws crop-to-fill semantics and no stretched
 *    image can ever appear;
 *  - worst-case memory: 40 × 192 × 192 × 4 bytes ≈ 5.9 MB, reclaimed with the process.
 */
object AudioPresetArt {

  /** Decode target: a preset card renders at ~72–100 dp; 192 px covers every density bucket. */
  private const val TARGET_PX = 192

  /** preset id -> drawable resource of the bundled illustration. One entry per catalog preset. */
  private val RES_BY_ID: Map<String, Int> = mapOf(
    // ---- Character Voice (20) ----
    "cv_male_voice" to R.drawable.audio_fx_cv_male_voice,
    "cv_female_voice" to R.drawable.audio_fx_cv_female_voice,
    "cv_deep_male" to R.drawable.audio_fx_cv_deep_male,
    "cv_deep_monster" to R.drawable.audio_fx_cv_deep_monster,
    "cv_baby_voice" to R.drawable.audio_fx_cv_baby_voice,
    "cv_child_voice" to R.drawable.audio_fx_cv_child_voice,
    "cv_teen_voice" to R.drawable.audio_fx_cv_teen_voice,
    "cv_elder_voice" to R.drawable.audio_fx_cv_elder_voice,
    "cv_robot_voice" to R.drawable.audio_fx_cv_robot_voice,
    "cv_ai_voice" to R.drawable.audio_fx_cv_ai_voice,
    "cv_alien_voice" to R.drawable.audio_fx_cv_alien_voice,
    "cv_cartoon_voice" to R.drawable.audio_fx_cv_cartoon_voice,
    "cv_chipmunk_voice" to R.drawable.audio_fx_cv_chipmunk_voice,
    "cv_giant_voice" to R.drawable.audio_fx_cv_giant_voice,
    "cv_demon_voice" to R.drawable.audio_fx_cv_demon_voice,
    "cv_ghost_voice" to R.drawable.audio_fx_cv_ghost_voice,
    "cv_radio_announcer" to R.drawable.audio_fx_cv_radio_announcer,
    "cv_narrator_voice" to R.drawable.audio_fx_cv_narrator_voice,
    "cv_helium_voice" to R.drawable.audio_fx_cv_helium_voice,
    "cv_anime_voice" to R.drawable.audio_fx_cv_anime_voice,
    // ---- Audio Filters (20) ----
    "af_studio_clean" to R.drawable.audio_fx_af_studio_clean,
    "af_vocal_clarity" to R.drawable.audio_fx_af_vocal_clarity,
    "af_podcast_pro" to R.drawable.audio_fx_af_podcast_pro,
    "af_bass_boost" to R.drawable.audio_fx_af_bass_boost,
    "af_deep_bass" to R.drawable.audio_fx_af_deep_bass,
    "af_treble_boost" to R.drawable.audio_fx_af_treble_boost,
    "af_warm_tone" to R.drawable.audio_fx_af_warm_tone,
    "af_bright_voice" to R.drawable.audio_fx_af_bright_voice,
    "af_soft_voice" to R.drawable.audio_fx_af_soft_voice,
    "af_radio_voice" to R.drawable.audio_fx_af_radio_voice,
    "af_telephone" to R.drawable.audio_fx_af_telephone,
    "af_vintage_radio" to R.drawable.audio_fx_af_vintage_radio,
    "af_cinematic" to R.drawable.audio_fx_af_cinematic,
    "af_concert_hall" to R.drawable.audio_fx_af_concert_hall,
    "af_small_room" to R.drawable.audio_fx_af_small_room,
    "af_large_hall" to R.drawable.audio_fx_af_large_hall,
    "af_echo_space" to R.drawable.audio_fx_af_echo_space,
    "af_reverb_studio" to R.drawable.audio_fx_af_reverb_studio,
    "af_noise_reduction" to R.drawable.audio_fx_af_noise_reduction,
    "af_voice_enhance" to R.drawable.audio_fx_af_voice_enhance,
  )

  private val cache = ConcurrentHashMap<String, Bitmap?>()

  /** True when [presetId] ships with a bundled illustration (the UI shows the waveform only otherwise). */
  fun hasArt(presetId: String): Boolean = RES_BY_ID.containsKey(presetId)

  /**
   * The preset's square illustration, decoded off-thread, cached, center-cropped to
   * [TARGET_PX]². Returns null only when the preset has no bundled art (the caller falls
   * back to the procedural waveform) or decoding fails (e.g. a corrupt resource — never
   * crash the panel for a thumbnail).
   */
  fun bitmap(preset: AudioEffectPreset, context: Context): Bitmap? {
    val res = RES_BY_ID[preset.id] ?: return null
    return cache.getOrPut(preset.id) { decode(context, res) }
  }

  fun clearCache() = cache.clear()

  private fun decode(context: Context, resId: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeResource(context.resources, resId, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

    val minSide = minOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
    var sample = 1
    while (minSide / (sample * 2) >= TARGET_PX) sample *= 2

    val decodeOpts = BitmapFactory.Options().apply {
      inSampleSize = sample
      inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = BitmapFactory.decodeResource(context.resources, resId, decodeOpts) ?: return@runCatching null
    centerCrop(decoded, TARGET_PX)
  }.getOrNull()

  /** Scale-to-fill + center crop into a [size]² immutable bitmap (never stretches). */
  private fun centerCrop(source: Bitmap, size: Int): Bitmap {
    if (source.width == size && source.height == size) return source
    val scale = maxOf(size.toFloat() / source.width, size.toFloat() / source.height)
    val scaledW = (source.width * scale).toInt().coerceAtLeast(size)
    val scaledH = (source.height * scale).toInt().coerceAtLeast(size)
    val scaled = Bitmap.createScaledBitmap(source, scaledW, scaledH, true)
    val x = ((scaledW - size) / 2).coerceAtLeast(0)
    val y = ((scaledH - size) / 2).coerceAtLeast(0)
    val cropped = Bitmap.createBitmap(scaled, x, y, size.coerceAtMost(scaledW), size.coerceAtMost(scaledH))
    if (scaled !== cropped && scaled !== source) scaled.recycle()
    if (source !== cropped && source !== scaled) source.recycle()
    return cropped
  }
}
