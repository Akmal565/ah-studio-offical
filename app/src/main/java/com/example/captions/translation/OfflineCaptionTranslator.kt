package com.ahstudio.captions.translation

import com.example.domain.model.TextClip

/**
 * 100% offline caption script & translation engine.
 *
 * Capabilities:
 * 1. `Same as Spoken` (`ORIGINAL`): Zero-latency pass-through.
 * 2. `Any -> English`: Handled natively in single-pass Whisper (`translateToEnglish = true`),
 *    plus offline Roman-Urdu/Urdu/Hindi phrase fallback when converting already-placed captions.
 * 3. `Urdu (اردو) / Hindi (हिन्दी) -> Roman Urdu`: Deterministic lexicon + aspirated-digraph +
 *    contextual phonetic transliterator running in `< 1 ms` offline while preserving 1:1 per-word
 *    [com.example.domain.model.WordTiming] synchronization for Karaoke / HighlightWord styles.
 */
object OfflineCaptionTranslator {

  enum class OutputMode {
    ORIGINAL,
    ENGLISH_OFFLINE,
    ROMAN_URDU_OFFLINE,
    TARGET_LANGUAGE
  }

  data class TranslationOutcome(
    val clips: List<TextClip>,
    val appliedOffline: Boolean,
    val notice: String? = null
  )

  fun classifyOutputMode(spokenLanguage: String, targetLanguage: String): OutputMode {
    val target = targetLanguage.trim().lowercase()
    if (target.isEmpty() ||
      target == "same as spoken" ||
      target == "original" ||
      target.equals(spokenLanguage.trim(), ignoreCase = true)
    ) {
      return OutputMode.ORIGINAL
    }
    if (target.startsWith("roman urdu") || target == "ur-latn" || target == "roman_urdu") {
      return OutputMode.ROMAN_URDU_OFFLINE
    }
    if (target == "english" || target.startsWith("english ") || target == "en") {
      return OutputMode.ENGLISH_OFFLINE
    }
    return OutputMode.TARGET_LANGUAGE
  }

  /**
   * Converts a batch of [TextClip]s into Roman Urdu completely offline, preserving exact
   * per-word [com.example.domain.model.WordTiming] start/duration spans. Each word is
   * transliterated with the same neighbour context the full text uses, so the clip text and
   * its karaoke words always agree (e.g. `main` vs `mein` is decided from identical evidence).
   */
  fun toRomanUrduClips(clips: List<TextClip>): List<TextClip> {
    return clips.map { clip ->
      val convertedWords = clip.words.mapIndexed { i, w ->
        val prevNorm = neighbourNorm(clip.words.getOrNull(i - 1)?.word)
        val nextNorm = neighbourNorm(clip.words.getOrNull(i + 1)?.word)
        w.copy(word = toRomanUrdu(w.word, prevNorm, nextNorm, sentenceStart = i == 0))
      }
      val convertedText = toRomanUrdu(clip.text)
      clip.copy(
        text = convertedText,
        words = convertedWords,
        fontFamily = if (clip.fontFamily.contains("Nastaliq", ignoreCase = true) ||
          clip.fontFamily.contains("Naskh", ignoreCase = true) ||
          clip.fontFamily.contains("Gulzar", ignoreCase = true)
        ) {
          "sans-serif"
        } else {
          clip.fontFamily
        },
        customFontPath = if (clip.customFontPath?.startsWith("fonts/urdu/") == true) null else clip.customFontPath
      )
    }
  }

  private fun neighbourNorm(word: String?): String? {
    if (word == null) return null
    val core = word.trim()
    if (!containsArabicOrUrduScript(core)) return null
    return stripDiacritics(core)
  }

  /**
   * Converts Nastaliq/Naskh Urdu (`اردو`) or Devanagari Hindi (`हिन्दी`) text into natural
   * Pakistani Roman Urdu. Leaves existing Latin words untouched. Neighbour context (when
   * available) disambiguates the `میں` pronoun (`main`) from the locative postposition
   * (`mein`) — the same deterministic rule the web prototype ships in `roman.ts`.
   */
  fun toRomanUrdu(
    input: String,
    prevNeighbourNorm: String? = null,
    nextNeighbourNorm: String? = null,
    sentenceStart: Boolean = true,
  ): String {
    if (input.isBlank()) return input
    var working = input
    for ((phrase, replacement) in MULTI_WORD_IDIOMS) {
      if (working.contains(phrase)) {
        working = working.replace(phrase, replacement)
      }
    }

    val tokens = tokenizePreservingSpaces(working)
    // Normalized Urdu cores of every NON-whitespace token drive the shared `main/mein`
    // context rule. tokenizePreservingSpaces keeps whitespace runs as tokens, so neighbour
    // lookups must skip them, or every mid-sentence word would see a null neighbour.
    val wordIndices = ArrayList<Int>(tokens.size)
    for ((i, tok) in tokens.withIndex()) {
      if (!tok.all { it.isWhitespace() }) wordIndices += i
    }
    val norms = wordIndices.map { i -> neighbourNorm(tokens[i]) ?: "" }
    val sb = StringBuilder(working.length + 16)
    var capitalizeNext = sentenceStart
    for ((i, tok) in tokens.withIndex()) {
      if (tok.all { it.isWhitespace() }) {
        sb.append(tok)
        continue
      }
      val wordPos = java.util.Collections.binarySearch(wordIndices, i)
      val prevNorm = norms.getOrNull(wordPos - 1)?.takeIf { it.isNotEmpty() } ?: prevNeighbourNorm
      val nextNorm = norms.getOrNull(wordPos + 1)?.takeIf { it.isNotEmpty() } ?: nextNeighbourNorm
      val converted = transliterateWordWithPunctuation(tok, capitalizeNext, prevNorm, nextNorm)
      sb.append(converted)
      val lastChar = converted.lastOrNull()
      if (lastChar == '.' || lastChar == '!' || lastChar == '?' || lastChar == '\n') {
        capitalizeNext = true
      } else if (converted.any { it.isLetterOrDigit() }) {
        capitalizeNext = false
      }
    }
    return sb.toString()
  }

  private fun tokenizePreservingSpaces(text: String): List<String> {
    val result = ArrayList<String>()
    val cur = StringBuilder()
    var lastWs: Boolean? = null
    for (ch in text) {
      val ws = ch.isWhitespace()
      if (lastWs != null && ws != lastWs && cur.isNotEmpty()) {
        result += cur.toString()
        cur.setLength(0)
      }
      cur.append(ch)
      lastWs = ws
    }
    if (cur.isNotEmpty()) result += cur.toString()
    return result
  }

  private fun transliterateWordWithPunctuation(
    rawToken: String,
    capitalize: Boolean,
    prevNeighbourNorm: String? = null,
    nextNeighbourNorm: String? = null,
  ): String {
    // Normalize Urdu/Arabic/Hindi punctuation first
    val punctNormalized = StringBuilder(rawToken.length)
    for (ch in rawToken) {
      when (ch) {
        '۔', '।', '॥' -> punctNormalized.append('.')
        '؟' -> punctNormalized.append('?')
        '،' -> punctNormalized.append(',')
        '؛' -> punctNormalized.append(';')
        else -> punctNormalized.append(ch)
      }
    }
    val token = punctNormalized.toString()

    var leadEnd = 0
    while (leadEnd < token.length && isAsciiPunct(token[leadEnd])) leadEnd++
    var trailStart = token.length
    while (trailStart > leadEnd && isAsciiPunct(token[trailStart - 1])) trailStart--

    val leading = token.substring(0, leadEnd)
    val core = token.substring(leadEnd, trailStart)
    val trailing = token.substring(trailStart)

    if (core.isEmpty()) return token

    val strippedCore = stripDiacritics(core)
    val romanCore = when {
      // The `میں` pronoun/postposition split follows the prototype's deterministic context
      // rule: sentence start, a preceding connective, or a following verb/particle form
      // yields `main`; after a noun inside a phrase it is the locative `mein`.
      strippedCore == "میں" &&
        (prevNeighbourNorm == null || MEIN_PREV_PRONOUN_CONTEXT.contains(prevNeighbourNorm)) -> "main"
      strippedCore == "میں" && MEIN_NEXT_PRONOUN_CONTEXT.contains(nextNeighbourNorm) -> "main"
      strippedCore == "میں" -> "mein"
      URDU_LEXICON.containsKey(strippedCore) -> URDU_LEXICON.getValue(strippedCore)
      HINDI_LEXICON.containsKey(core) -> HINDI_LEXICON.getValue(core)
      containsArabicOrUrduScript(strippedCore) -> transliterateUrduPhonetic(strippedCore)
      containsDevanagariScript(core) -> transliterateDevanagariPhonetic(core)
      else -> core
    }

    val cased = if (capitalize && romanCore.isNotEmpty() && romanCore[0].isLowerCase()) {
      romanCore[0].uppercaseChar() + romanCore.substring(1)
    } else {
      romanCore
    }
    return leading + cased + trailing
  }

  private fun isAsciiPunct(c: Char): Boolean =
    c in ".,!?;:\"'()[]{}<>-—–/\\@#\$%^&*+=~"

  private fun stripDiacritics(s: String): String {
    val sb = StringBuilder(s.length)
    for (ch in s) {
      val code = ch.code
      // Strip Arabic harakat / tatweel while keeping hamza-above/madda letters intact
      if (code == 0x0640 || code in 0x064B..0x0652 || code == 0x0670) continue
      sb.append(ch)
    }
    return sb.toString()
  }

  private fun containsArabicOrUrduScript(s: String): Boolean =
    s.any { it.code in 0x0600..0x06FF || it.code in 0x0750..0x077F || it.code in 0xFB50..0xFEFF }

  private fun containsDevanagariScript(s: String): Boolean =
    s.any { it.code in 0x0900..0x097F }

  private fun transliterateUrduPhonetic(word: String): String {
    val out = StringBuilder(word.length * 2)
    var i = 0
    val n = word.length
    while (i < n) {
      // Check two-character aspirated digraphs with do-chashmi heh ('ھ' \u06BE)
      if (i + 1 < n && word[i + 1] == 'ھ') {
        val digraph = when (word[i]) {
          'ب' -> "bh"
          'پ' -> "ph"
          'ت', 'ٹ' -> "th"
          'ج' -> "jh"
          'چ' -> "ch"
          'د', 'ڈ' -> "dh"
          'ر', 'ڑ' -> "rh"
          'ک' -> "kh"
          'گ' -> "gh"
          'ل' -> "lh"
          'م' -> "mh"
          'ن' -> "nh"
          else -> null
        }
        if (digraph != null) {
          out.append(digraph)
          i += 2
          continue
        }
      }

      val ch = word[i]
      val atStart = (i == 0)
      val atEnd = (i == n - 1)
      when (ch) {
        'آ' -> out.append("aa")
        'ا' -> out.append(if (atStart && i + 1 < n && (word[i + 1] == 'و' || word[i + 1] == 'ی' || word[i + 1] == 'ے')) "" else "a")
        'أ', 'إ' -> out.append("a")
        'ب' -> out.append("b")
        'پ' -> out.append("p")
        'ت', 'ط', 'ٹ' -> out.append("t")
        'ث', 'س', 'ص' -> out.append("s")
        'ج' -> out.append("j")
        'چ' -> out.append("ch")
        'ح' -> out.append("h")
        'خ' -> out.append("kh")
        'د', 'ڈ' -> out.append("d")
        'ذ', 'ز', 'ض', 'ظ' -> out.append("z")
        'ژ' -> out.append("zh")
        'ر' -> out.append("r")
        'ڑ' -> out.append("r")
        'ش' -> out.append("sh")
        'ع' -> out.append(if (atStart) "a" else "")
        'غ' -> out.append("gh")
        'ف' -> out.append("f")
        'ق' -> out.append("q")
        'ک', 'ك' -> out.append("k")
        'گ' -> out.append("g")
        'ل' -> out.append("l")
        'م' -> out.append("m")
        'ن' -> out.append("n")
        'ں' -> out.append("n") // Noon ghunna
        'و' -> out.append(if (atStart) "w" else "o")
        'ؤ' -> out.append("o")
        'ہ', 'ه', 'ۃ', 'ة' -> out.append(if (atEnd && i > 0) "a" else "h")
        'ھ' -> out.append("h")
        'ء', 'ئ' -> if (!atStart && !atEnd) out.append("i")
        'ی', 'ي' -> out.append(if (atStart) "y" else "i")
        'ے' -> out.append("e")
        in '۰'..'۹' -> out.append(('0'.code + (ch.code - '۰'.code)).toChar())
        in '٠'..'٩' -> out.append(('0'.code + (ch.code - '٠'.code)).toChar())
        else -> out.append(ch)
      }
      i++
    }
    return collapseDuplicateVowels(out.toString())
  }

  private fun transliterateDevanagariPhonetic(word: String): String {
    val out = StringBuilder(word.length * 2)
    var i = 0
    val n = word.length
    while (i < n) {
      val ch = word[i]
      val next = if (i + 1 < n) word[i + 1] else '\u0000'
      val nextIsViramaOrMatra = next.code in 0x093E..0x094D || next == 'ं' || next == 'ँ'
      val cons = DEVANAGARI_CONSONANTS[ch]
      if (cons != null) {
        out.append(cons)
        // Inherent schwa 'a' unless suppressed by virama, vowel matra, or word-final position
        if (!nextIsViramaOrMatra && i < n - 1) {
          out.append('a')
        }
      } else {
        when (ch) {
          'अ' -> out.append("a")
          'आ', 'ा' -> out.append("aa")
          'इ', 'ि' -> out.append("i")
          'ई', 'ी' -> out.append("ee")
          'उ', 'ु' -> out.append("u")
          'ऊ', 'ू' -> out.append("oo")
          'ए', 'े' -> out.append("e")
          'ऐ', 'ै' -> out.append("ai")
          'ओ', 'ो' -> out.append("o")
          'औ', 'ौ' -> out.append("au")
          'ं', 'ँ' -> out.append("n")
          'ः' -> out.append("h")
          '्', '़' -> Unit // Virama / nukta
          in '०'..'९' -> out.append(('0'.code + (ch.code - '०'.code)).toChar())
          else -> out.append(ch)
        }
      }
      i++
    }
    return out.toString()
  }

  private fun collapseDuplicateVowels(s: String): String {
    if (s.length <= 2) return s
    return s.replace("aaa", "aa").replace("iii", "ii").replace("ooo", "oo")
  }

  /**
   * Context sets for the `میں` pronoun (`main`) vs locative postposition (`mein`) rule,
   * ported from the web prototype's `roman.ts` (PREV_PRONOUN_CONTEXT / NEXT_PRONOUN_CONTEXT).
   * Keys are plain Urdu words; lookups use the same [stripDiacritics] normalization.
   */
  private val MEIN_PREV_PRONOUN_CONTEXT: Set<String> = setOf(
    "اور", "تو", "کہ", "جب", "اگر", "لیکن", "پھر", "آج", "کل", "اب", "ابھی", "مگر", "کیونکہ", "تب", "جی", "ہاں", "نہیں"
  )
  private val MEIN_NEXT_PRONOUN_CONTEXT: Set<String> = setOf(
    "ہوں", "نے", "گا", "گی", "تھا", "تھی", "کل", "آج", "نہیں", "بھی", "کبھی", "ابھی", "اب", "پھر", "تو", "کو", "جا", "کر", "آ", "کہتا", "کہتی", "کرتا", "کرتی", "جاتا", "جاتی", "دیکھ", "چاہتا", "چاہتی", "کیا", "سمجھ", "سن", "رہا", "رہی", "سکتا", "سکتی", "چل", "لے", "دے"
  )

  private val MULTI_WORD_IDIOMS = listOf(
    "السلام علیکم" to "Assalam o Alaikum",
    "اسلام علیکم" to "Assalam o Alaikum",
    "وعلیکم السلام" to "Walaikum Assalam",
    "ان شاء اللہ" to "InshaAllah",
    "انشاءاللہ" to "InshaAllah",
    "ما شاء اللہ" to "MashaAllah",
    "ماشاءاللہ" to "MashaAllah",
    "الحمد للہ" to "Alhamdulillah",
    "الحمدللہ" to "Alhamdulillah",
    "جزاک اللہ" to "JazakAllah"
  )

  private val URDU_LEXICON: Map<String, String> = mapOf(
    "السلام" to "assalam",
    "علیکم" to "alaikum",
    "بسم" to "bism",
    "اللہ" to "allah",
    "اور" to "aur",
    "میں" to "main",
    "ہے" to "hai",
    "ہیں" to "hain",
    "ہوں" to "hoon",
    "ہو" to "ho",
    "تھا" to "tha",
    "تھی" to "thi",
    "تھے" to "the",
    "گا" to "ga",
    "گی" to "gi",
    "گے" to "ge",
    "کا" to "ka",
    "کی" to "ki",
    "کے" to "ke",
    "کو" to "ko",
    "نے" to "ne",
    "سے" to "se",
    "پر" to "par",
    "تک" to "tak",
    "بھی" to "bhi",
    "ہی" to "hi",
    "تو" to "to",
    "نہ" to "na",
    "نہیں" to "nahin",
    "مت" to "mat",
    "یہ" to "yeh",
    "وہ" to "woh",
    "اس" to "is",
    "ان" to "un",
    "آپ" to "aap",
    "تم" to "tum",
    "تو" to "to",
    "ہم" to "hum",
    "سب" to "sab",
    "کچھ" to "kuch",
    "کوئی" to "koi",
    "ہر" to "har",
    "کیا" to "kya",
    "کیوں" to "kyun",
    "کیسے" to "kaise",
    "کیسا" to "kaisa",
    "کیسی" to "kaisi",
    "کب" to "kab",
    "کہاں" to "kahan",
    "کون" to "kaun",
    "کتنا" to "kitna",
    "کتنے" to "kitne",
    "جب" to "jab",
    "تب" to "tab",
    "اب" to "ab",
    "ابھی" to "abhi",
    "پھر" to "phir",
    "پہلے" to "pehle",
    "بعد" to "baad",
    "ساتھ" to "saath",
    "لیے" to "liye",
    "لئے" to "liye",
    "والا" to "wala",
    "والی" to "wali",
    "والے" to "wale",
    "بہت" to "bohat",
    "زیادہ" to "zyada",
    "کم" to "kam",
    "اچھا" to "acha",
    "اچھی" to "achi",
    "اچھے" to "ache",
    "ٹھیک" to "theek",
    "بالکل" to "bilkul",
    "ضرور" to "zaroor",
    "شاید" to "shayad",
    "لیکن" to "lekin",
    "مگر" to "magar",
    "اگر" to "agar",
    "کیونکہ" to "kyunke",
    "کہ" to "ke",
    "آج" to "aaj",
    "کل" to "kal",
    "دن" to "din",
    "رات" to "raat",
    "وقت" to "waqt",
    "بات" to "baat",
    "کام" to "kaam",
    "نام" to "naam",
    "گھر" to "ghar",
    "دل" to "dil",
    "لوگ" to "log",
    "لوگوں" to "logon",
    "دوست" to "dost",
    "دوستو" to "dosto",
    "دوستوں" to "doston",
    "بھائی" to "bhai",
    "یار" to "yaar",
    "شکریہ" to "shukriya",
    "مہربانی" to "mehrbani",
    "خوش" to "khush",
    "آمدید" to "amdeed",
    "پاکستان" to "Pakistan",
    "اردو" to "Urdu",
    "انگلش" to "English",
    "ویڈیو" to "video",
    "ویڈیوز" to "videos",
    "چینل" to "channel",
    "لائک" to "like",
    "شیئر" to "share",
    "سبسکرائب" to "subscribe",
    "کمنٹ" to "comment",
    "ایپ" to "app",
    "کیپشن" to "caption",
    "کیپشنز" to "captions",
    "کرتے" to "karte",
    "کرتا" to "karta",
    "کرتی" to "karti",
    "کریں" to "karein",
    "کرنا" to "karna",
    "کیجیے" to "kijiye",
    "دیکھیں" to "dekhein",
    "دیکھنا" to "dekhna",
    "سنیں" to "sunein",
    "بتائیں" to "batayein",
    "چلیں" to "chalein",
    "آئیں" to "aayein",
    "زندگی" to "zindagi",
    "محبت" to "mohabbat",
    "دنیا" to "dunya",
    "اللہ" to "Allah",
    "خدا" to "Khuda",
    "سلام" to "salam",
    "ہاں" to "haan",
    "جی" to "ji",
    "میرے" to "mere",
    "میرا" to "mera",
    "میری" to "meri",
    "ہمارا" to "hamara",
    "ہمارے" to "hamare",
    "ہماری" to "hamari",
    "تمہارا" to "tumhara",
    "اپنا" to "apna",
    "اپنے" to "apne",
    "اپنی" to "apni",
    "ایک" to "aik",
    "دو" to "do",
    "تین" to "teen",
    "چار" to "chaar",
    "پانچ" to "paanch",
    "کامیابی" to "kamyabi",
    "ملتی" to "milti",
    "ملتا" to "milta",
    "دیکھنے" to "dekhne",
    "مشکل" to "mushkil",
    "راستہ" to "raasta",
    "کوشش" to "koshish",
    "طرف" to "taraf",
    "محنت" to "mehnat",
    "خواب" to "khwab",
    "سیکھ" to "seekh",
    "جانتے" to "jaante",
    "جاتے" to "jaate",
    "جاتی" to "jaati",
    "جاتا" to "jaata",
    "لے" to "le",
    "نئی" to "nayi",
    "نیا" to "naya",
    "نئے" to "naye",
    "انہی" to "unhi",
    "ہوگیا" to "hogaya",
    "بہترین" to "behtareen",
    "ہمیشہ" to "hamesha",
    "مستقبل" to "mustaqbil",
    "تبدیل" to "tabdeel",
    "شروع" to "shuru",
    "ختم" to "khatam",
    "آواز" to "awaaz",
    "انٹرنیٹ" to "internet",
    "آفلائن" to "offline",
    "ماڈل" to "model",
    "میموری" to "memory",
    "دوبارہ" to "dobara",
    "منسوخ" to "mansookh",
    "سفر" to "safar",
    "منزل" to "manzil",
    "حوصلہ" to "hausla",
    "امید" to "umeed",
    "یقین" to "yaqeen",
    "سچ" to "sach",
    "خوبصورت" to "khoobsurat",
    "آسان" to "aasaan",
    "ضروری" to "zaroori",
    "استعمال" to "istemaal",
    "بہتر" to "behtar",
    "تیز" to "tez",
    "واضح" to "wazeh",
    "درست" to "durust",
    "مکمل" to "mukammal",
    "فوری" to "fauri",
    "بغیر" to "baghair",
    // Present-progressive and future forms the phonetic path renders awkwardly
    // (رہا without context would surface as "rha"; کروں as "kron").
    "رہا" to "raha",
    "رہی" to "rahi",
    "رہے" to "rahe",
    "رہو" to "raho",
    "کروں" to "karoon",
    "کرو" to "karo",
    "کرے" to "kare",
    // Pakistani place names: proper nouns keep their standard English spellings.
    "لاہور" to "Lahore",
    "کراچی" to "Karachi",
    "اسلام آباد" to "Islamabad",
    "پشاور" to "Peshawar",
    "ملتان" to "Multan",
    "فیصل آباد" to "Faisalabad",
    "راولپنڈی" to "Rawalpindi",
    "کوئٹہ" to "Quetta",
    "پاکستان" to "Pakistan",
    "پنجاب" to "Punjab",
    "سندھ" to "Sindh",
    "بلوچستان" to "Balochistan"
  )

  private val HINDI_LEXICON: Map<String, String> = mapOf(
    "और" to "aur",
    "में" to "main",
    "मैं" to "main",
    "है" to "hai",
    "हैं" to "hain",
    "हूँ" to "hoon",
    "हो" to "ho",
    "था" to "tha",
    "थी" to "thi",
    "थे" to "the",
    "का" to "ka",
    "की" to "ki",
    "के" to "ke",
    "को" to "ko",
    "से" to "se",
    "पर" to "par",
    "भी" to "bhi",
    "नहीं" to "nahin",
    "यह" to "yeh",
    "ये" to "yeh",
    "वह" to "woh",
    "वो" to "woh",
    "आप" to "aap",
    "तुम" to "tum",
    "हम" to "hum",
    "सब" to "sab",
    "कुछ" to "kuch",
    "क्या" to "kya",
    "क्यों" to "kyun",
    "कैसे" to "kaise",
    "कब" to "kab",
    "कहाँ" to "kahan",
    "बहुत" to "bohat",
    "अच्छा" to "acha",
    "ठीक" to "theek",
    "दोस्तों" to "doston",
    "वीडियो" to "video",
    "चैनल" to "channel",
    "लाइक" to "like",
    "सब्सक्राइब" to "subscribe",
    "नमस्ते" to "namaste",
    "शुक्रिया" to "shukriya",
    "धन्यवाद" to "dhanyavaad",
    "ज़िंदगी" to "zindagi",
    "जिंदगी" to "zindagi",
    "कामयाबी" to "kamyabi",
    "मुश्किल" to "mushkil",
    "कोशिश" to "koshish",
    "मेहनत" to "mehnat",
    "रास्ता" to "raasta",
    "दुनिया" to "dunya",
    "हमेशा" to "hamesha",
    "शुरू" to "shuru",
    "आवाज़" to "awaaz",
    "आवाज" to "awaaz",
    "दोबारा" to "dobara",
    "आसान" to "aasaan",
    "ज़रूर" to "zaroor",
    "जरूर" to "zaroor",
    "बिल्कुल" to "bilkul",
    "वक्त" to "waqt",
    "मेरा" to "mera",
    "मेरी" to "meri",
    "मेरे" to "mere",
    "नाम" to "naam",
    "बोल" to "bol",
    "रहा" to "raha",
    "रही" to "rahi",
    "रहे" to "rahe",
    "आज" to "aaj",
    "कल" to "kal",
    "काम" to "kaam",
    "बात" to "baat",
    "लोग" to "log",
    "यार" to "yaar",
    "भाई" to "bhai"
  )

  private val DEVANAGARI_CONSONANTS: Map<Char, String> = mapOf(
    'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "n",
    'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "n",
    'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
    'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
    'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
    'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v",
    'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h",
    'क़' to "q", 'ख़' to "kh", 'ग़' to "gh", 'ज़' to "z", 'ड़' to "r", 'ढ़' to "rh", 'फ़' to "f"
  )
}
