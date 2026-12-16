package com.example.ui.components.audio

import com.example.domain.model.VoiceEffect
import java.util.Locale

enum class AudioSubPanel {
  MAIN_GRID,
  SOUNDS_LIBRARY,
  RECORD,
  VOICE_ENHANCE,
  VOICE_CHANGER,
  TEXT_TO_AUDIO,
  MUSIC_LIBRARY,
  COPYRIGHT_CHECK,
  MASTER
}

/**
 * Voice changer catalog. Category names describe what the DSP actually does (EQ, resample
 * pitch-shift, delay/chorus, bitcrush) — no "song generation" or "autotune" is claimed.
 */
data class VoiceChangerItem(
  val id: String,
  val name: String,
  val category: String, // "Voice Filters", "Voice Characters", "Voice FX Presets", "Favourite"
  val icon: String,
  val voiceEffect: VoiceEffect,
  val pitchShift: Float = 0f
)

object VoiceChangerCatalog {
  val FILTERS = listOf(
    VoiceChangerItem("vf_deep", "Deep Voice", "Voice Filters", "👹", VoiceEffect.DEEP_VOICE, -5f),
    VoiceChangerItem("vf_chipmunk", "Chipmunk", "Voice Filters", "🐿️", VoiceEffect.CHIPMUNK, 6f),
    VoiceChangerItem("vf_robot", "Robot", "Voice Filters", "🤖", VoiceEffect.ROBOT, 0f),
    VoiceChangerItem("vf_echo", "Echo Reverb", "Voice Filters", "🏛️", VoiceEffect.ECHO_REVERB, 0f),
    VoiceChangerItem("vf_telephone", "Telephone", "Voice Filters", "☎️", VoiceEffect.TELEPHONE, 0f),
    VoiceChangerItem("vf_radio", "AM Radio", "Voice Filters", "📻", VoiceEffect.RADIO, 0f),
    VoiceChangerItem("vf_megaphone", "Megaphone", "Voice Filters", "📢", VoiceEffect.MEGAPHONE, 0f),
    VoiceChangerItem("vf_anonymous", "Anonymous", "Voice Filters", "🕵️", VoiceEffect.ANONYMOUS, -3f),
    VoiceChangerItem("vf_vocoder", "Vocoder", "Voice Filters", "🎛️", VoiceEffect.VOCODER, 0f),
    VoiceChangerItem("vf_chiptune", "8-Bit Crush", "Voice Filters", "🕹️", VoiceEffect.CHIPTUNE, 0f),
    VoiceChangerItem("vf_disco", "Disco Chorus", "Voice Filters", "🪩", VoiceEffect.DISCO, 2f),
    VoiceChangerItem("vf_cartoon", "Cartoon Bounce", "Voice Filters", "🤪", VoiceEffect.CARTOON, 4f)
  )

  val CHARACTERS = listOf(
    VoiceChangerItem("vc_giant", "Giant Titan", "Voice Characters", "🗿", VoiceEffect.GIANT, -7f),
    VoiceChangerItem("vc_elf", "Tiny Pixie", "Voice Characters", "🧚", VoiceEffect.ELF, 7f),
    VoiceChangerItem("vc_alien", "Alien Invader", "Voice Characters", "👽", VoiceEffect.ALIEN, 3f),
    VoiceChangerItem("vc_villain", "Dark Lord", "Voice Characters", "🦹", VoiceEffect.DEEP_VOICE, -6f),
    VoiceChangerItem("vc_bunny", "Cartoon Bunny", "Voice Characters", "🐰", VoiceEffect.CARTOON, 5f),
    VoiceChangerItem("vc_astronaut", "Astronaut", "Voice Characters", "👨‍🚀", VoiceEffect.RADIO, 0f),
    VoiceChangerItem("vc_detective", "Detective Noir", "Voice Characters", "🕵️‍♂️", VoiceEffect.TELEPHONE, -2f),
    VoiceChangerItem("vc_ghost", "Ghost Whisper", "Voice Characters", "👻", VoiceEffect.ECHO_REVERB, 1f)
  )

  val VOICE_FX_PRESETS = listOf(
    VoiceChangerItem("ss_autotune", "Bright Vocal Lift", "Voice FX Presets", "🎤", VoiceEffect.AUTOTUNE, 2f),
    VoiceChangerItem("ss_rnb", "Smooth Vocal Tone", "Voice FX Presets", "🎶", VoiceEffect.SPEECH_TO_SONG, 1f),
    VoiceChangerItem("ss_synthwave", "Retro Chorus", "Voice FX Presets", "🎹", VoiceEffect.DISCO, 0f),
    VoiceChangerItem("ss_chiptune_song", "8-Bit Arcade FX", "Voice FX Presets", "🕹️", VoiceEffect.CHIPTUNE, 3f)
  )

  val ALL_EFFECTS = FILTERS + CHARACTERS + VOICE_FX_PRESETS
}

data class RoyaltyFreeMusicTrack(
  val id: String,
  val title: String,
  val artist: String,
  val genre: String,
  val durationMs: Long,
  val icon: String
)

object MusicCatalog {
  /** Device library is queried at runtime; this list is no longer seeded with demo tracks. */
  val TRACKS: List<RoyaltyFreeMusicTrack> = emptyList()
}

data class TTSVoice(
  val id: String,
  val name: String,
  val subtitle: String,
  val locale: Locale,
  val iconEmoji: String,
  val pitch: Float = 1.0f,
  val speed: Float = 1.0f
)

object TTSVoicesCatalog {
  val VOICES = listOf(
    // Urdu Voices
    TTSVoice("ur_male_hamza", "اردو - مردانہ (Hamza)", "Urdu (Pakistan) Natural Male", Locale("ur", "PK"), "🇵🇰", pitch = 0.95f, speed = 0.95f),
    TTSVoice("ur_female_fatima", "اردو - زنانہ (Fatima)", "Urdu (Pakistan) Gentle Female", Locale("ur", "PK"), "🇵🇰", pitch = 1.15f, speed = 0.95f),
    TTSVoice("ur_poetic_narrator", "اردو - صوتی راوی (Iqbal)", "Urdu Poetic Deep Narrator", Locale("ur", "PK"), "🇵🇰", pitch = 0.85f, speed = 0.9f),

    // English Voices
    TTSVoice("en_us_david", "US Male (David)", "American Broadcast English", Locale.US, "🇺🇸", pitch = 0.95f, speed = 1.0f),
    TTSVoice("en_us_sarah", "US Female (Sarah)", "American Warm Friendly", Locale.US, "🇺🇸", pitch = 1.1f, speed = 1.0f),
    TTSVoice("en_uk_arthur", "UK Narrator (Arthur)", "British Documentary Tone", Locale.UK, "🇬🇧", pitch = 0.9f, speed = 0.92f),
    TTSVoice("en_au_liam", "Australian (Liam)", "Australian Casual Story", Locale("en", "AU"), "🇦🇺", pitch = 1.0f, speed = 1.05f),

    // English Characters
    TTSVoice("en_char_anime", "Anime Narrator", "Dynamic Hero Voice", Locale.US, "⚡", pitch = 1.3f, speed = 1.1f),
    TTSVoice("en_char_dj", "Radio DJ Host", "Punchy Energetic Broadcaster", Locale.US, "🎙️", pitch = 0.95f, speed = 1.12f),
    TTSVoice("en_char_grandpa", "Old Storyteller", "Warm Vintage Wisdom", Locale.US, "👴", pitch = 0.8f, speed = 0.85f),
    TTSVoice("en_char_action", "Cinematic Hero", "Deep Dramatic Movie Voice", Locale.US, "🎬", pitch = 0.75f, speed = 0.9f),

    // Other Languages
    TTSVoice("ar_arabic_omar", "العربية (Omar)", "Modern Standard Arabic", Locale("ar"), "🇸🇦", pitch = 1.0f, speed = 1.0f),
    TTSVoice("hi_hindi_aarav", "हिन्दी (Aarav)", "Hindi Natural Voice", Locale("hi", "IN"), "🇮🇳", pitch = 1.0f, speed = 1.0f),
    TTSVoice("es_spanish_sofia", "Español (Sofia)", "Castilian Natural Spanish", Locale("es", "ES"), "🇪🇸", pitch = 1.05f, speed = 1.0f),
  )
}
