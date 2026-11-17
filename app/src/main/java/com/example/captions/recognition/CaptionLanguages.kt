package com.ahstudio.captions.recognition

object CaptionLanguages {
    fun tag(language: String): String {
        val raw = language.trim().lowercase()
        return when {
            raw.isEmpty() || raw == "auto" || raw.startsWith("auto") -> "auto"
            raw == "roman urdu" || raw == "roman_urdu" || raw == "ur-latn" -> "ur-Latn"
            raw.startsWith("en") || raw == "english" -> "en"
            raw.startsWith("ur") || raw == "urdu" || raw == "اردو" -> "ur"
            raw.startsWith("ar") || raw == "arabic" || raw == "العربية" -> "ar"
            raw.startsWith("hi") || raw == "hindi" || raw == "हिन्दी" -> "hi"
            raw.startsWith("es") || raw == "spanish" -> "es"
            raw.startsWith("fr") || raw == "french" -> "fr"
            raw.startsWith("de") || raw == "german" -> "de"
            raw.startsWith("zh") || raw == "chinese" || raw == "中文" -> "zh"
            raw.startsWith("ja") || raw == "japanese" -> "ja"
            raw.startsWith("ko") || raw == "korean" -> "ko"
            raw.startsWith("pt") || raw == "portuguese" -> "pt"
            raw.startsWith("it") || raw == "italian" -> "it"
            raw.startsWith("tr") || raw == "turkish" -> "tr"
            raw.startsWith("ru") || raw == "russian" -> "ru"
            raw.startsWith("id") || raw == "indonesian" -> "id"
            raw.startsWith("bn") || raw == "bengali" -> "bn"
            raw.startsWith("pa") || raw == "punjabi" -> "pa"
            raw.startsWith("ps") || raw == "pashto" -> "ps"
            raw.startsWith("fa") || raw == "persian" -> "fa"
            raw.length == 2 -> raw
            else -> "auto"
        }
    }

    fun isRtlLanguage(tagOrText: String): Boolean {
        val norm = tagOrText.trim().lowercase()
        if (norm == "ur" || norm == "ar" || norm == "fa" || norm == "ps" || norm == "he") {
            return true
        }
        return tagOrText.any { ch ->
            val code = ch.code
            code in 0x0600..0x06FF ||
                code in 0x0750..0x077F ||
                code in 0x08A0..0x08FF ||
                code in 0xFB50..0xFDFF ||
                code in 0xFE70..0xFEFF
        }
    }
}
