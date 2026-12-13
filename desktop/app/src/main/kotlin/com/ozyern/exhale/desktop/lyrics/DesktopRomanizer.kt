/*
 * Exhale Project Original (2026)
 * ozyern (github.com/ozyern)
 * Licensed Under GPL-3.0 | see git history for contributors
 */

package com.ozyern.exhale.desktop.lyrics

/**
 * Pure-Kotlin transliteration for desktop lyrics (no Android dependencies):
 * supports Korean Hangul, Japanese Hiragana/Katakana, Hindi Devanagari,
 * Punjabi Gurmukhi, and Cyrillic scripts (Russian, Ukrainian, Serbian,
 * Bulgarian, Belarusian, Kyrgyz, Macedonian). Provider-supplied TTML
 * transliterations take precedence whenever present.
 */
object DesktopRomanizer {
    private val cyrillicWordSep = Regex("((?<=\\s|[.,!?;])|(?=\\s|[.,!?;]))")
    private val cyrillicPunct = Regex("[.,!?;]")

    private val kanaRomajiMap: Map<String, String> = mapOf(
        "キャ" to "kya", "キュ" to "kyu", "キョ" to "kyo",
        "シャ" to "sha", "シュ" to "shu", "ショ" to "sho",
        "チャ" to "cha", "チュ" to "chu", "チョ" to "cho",
        "ニャ" to "nya", "ニュ" to "nyu", "ニョ" to "nyo",
        "ヒャ" to "hya", "ヒュ" to "hyu", "ヒョ" to "hyo",
        "ミャ" to "mya", "ミュ" to "myu", "ミョ" to "myo",
        "リャ" to "rya", "リュ" to "ryu", "リョ" to "ryo",
        "ギャ" to "gya", "ギュ" to "gyu", "ギョ" to "gyo",
        "ジャ" to "ja", "ジュ" to "ju", "ジョ" to "jo",
        "ヂャ" to "ja", "ヂュ" to "ju", "ヂョ" to "jo",
        "ビャ" to "bya", "ビュ" to "byu", "ビョ" to "byo",
        "ピャ" to "pya", "ピュ" to "pyu", "ピョ" to "pyo",
        "ファ" to "fa", "フィ" to "fi", "フェ" to "fe", "フォ" to "fo",
        "ウィ" to "wi", "ウェ" to "we", "ウォ" to "wo",
        "ヴァ" to "va", "ヴィ" to "vi", "ヴ" to "vu", "ヴェ" to "ve", "ヴォ" to "vo",
        "ティ" to "ti", "ディ" to "di", "デュ" to "dyu",
        "チェ" to "che", "シェ" to "she", "ジェ" to "je",
        "ツァ" to "tsa", "ツィ" to "tsi", "ツェ" to "tse", "ツォ" to "tso",
        "ア" to "a", "イ" to "i", "ウ" to "u", "エ" to "e", "オ" to "o",
        "カ" to "ka", "キ" to "ki", "ク" to "ku", "ケ" to "ke", "コ" to "ko",
        "サ" to "sa", "シ" to "shi", "ス" to "su", "セ" to "se", "ソ" to "so",
        "タ" to "ta", "チ" to "chi", "ツ" to "tsu", "テ" to "te", "ト" to "to",
        "ナ" to "na", "ニ" to "ni", "ヌ" to "nu", "ネ" to "ne", "ノ" to "no",
        "ハ" to "ha", "ヒ" to "hi", "フ" to "fu", "ヘ" to "he", "ホ" to "ho",
        "マ" to "ma", "ミ" to "mi", "ム" to "mu", "メ" to "me", "モ" to "mo",
        "ヤ" to "ya", "ユ" to "yu", "ヨ" to "yo",
        "ラ" to "ra", "リ" to "ri", "ル" to "ru", "レ" to "re", "ロ" to "ro",
        "ワ" to "wa", "ヲ" to "o", "ン" to "n",
        "ガ" to "ga", "ギ" to "gi", "グ" to "gu", "ゲ" to "ge", "ゴ" to "go",
        "ザ" to "za", "ジ" to "ji", "ズ" to "zu", "ゼ" to "ze", "ゾ" to "zo",
        "ダ" to "da", "ヂ" to "ji", "ヅ" to "zu", "デ" to "de", "ド" to "do",
        "バ" to "ba", "ビ" to "bi", "ブ" to "bu", "ベ" to "be", "ボ" to "bo",
        "パ" to "pa", "ピ" to "pi", "プ" to "pu", "ペ" to "pe", "ポ" to "po",
        "ァ" to "a", "ィ" to "i", "ゥ" to "u", "ェ" to "e", "ォ" to "o",
        "ャ" to "ya", "ュ" to "yu", "ョ" to "yo",
        "ー" to "",
    )

    private val hangulCho = mapOf(
        "ᄀ" to "g", "ᄁ" to "kk", "ᄂ" to "n", "ᄃ" to "d",
        "ᄄ" to "tt", "ᄅ" to "r", "ᄆ" to "m", "ᄇ" to "b",
        "ᄈ" to "pp", "ᄉ" to "s", "ᄊ" to "ss", "ᄋ" to "",
        "ᄌ" to "j", "ᄍ" to "jj", "ᄎ" to "ch", "ᄏ" to "k",
        "ᄐ" to "t", "ᄑ" to "p", "ᄒ" to "h",
    )

    private val hangulJung = mapOf(
        "ᅡ" to "a", "ᅢ" to "ae", "ᅣ" to "ya", "ᅤ" to "yae",
        "ᅥ" to "eo", "ᅦ" to "e", "ᅧ" to "yeo", "ᅨ" to "ye",
        "ᅩ" to "o", "ᅪ" to "wa", "ᅫ" to "wae", "ᅬ" to "oe",
        "ᅭ" to "yo", "ᅮ" to "u", "ᅯ" to "wo", "ᅰ" to "we",
        "ᅱ" to "wi", "ᅲ" to "yu", "ᅳ" to "eu", "ᅴ" to "eui",
        "ᅵ" to "i",
    )

    private val hangulJong = mapOf(
        "ᆨ" to "k", "ᆨᄋ" to "g", "ᆨᄂ" to "ngn", "ᆨᄅ" to "ngn", "ᆨᄆ" to "ngm", "ᆨᄒ" to "kh",
        "ᆩ" to "kk", "ᆩᄋ" to "kg", "ᆩᄂ" to "ngn", "ᆩᄅ" to "ngn", "ᆩᄆ" to "ngm", "ᆩᄒ" to "kh",
        "ᆪ" to "k", "ᆪᄋ" to "ks", "ᆪᄂ" to "ngn", "ᆪᄅ" to "ngn", "ᆪᄆ" to "ngm", "ᆪᄒ" to "kch",
        "ᆫ" to "n", "ᆫᄅ" to "ll", "ᆬ" to "n", "ᆬᄋ" to "nj", "ᆬᄂ" to "nn", "ᆬᄅ" to "nn",
        "ᆬᄆ" to "nm", "ᆬᄒ" to "nch", "ᆭ" to "n", "ᆭᄋ" to "nh", "ᆭᄅ" to "nn", "ᆮ" to "t",
        "ᆮᄋ" to "d", "ᆮᄂ" to "nn", "ᆮᄅ" to "nn", "ᆮᄆ" to "nm", "ᆮᄒ" to "th", "ᆯ" to "l",
        "ᆯᄋ" to "r", "ᆯᄂ" to "ll", "ᆯᄅ" to "ll", "ᆰ" to "k", "ᆰᄋ" to "lg", "ᆰᄂ" to "ngn",
        "ᆰᄅ" to "ngn", "ᆰᄆ" to "ngm", "ᆰᄒ" to "lkh", "ᆱ" to "m", "ᆱᄋ" to "lm", "ᆱᄂ" to "mn",
        "ᆱᄅ" to "mn", "ᆱᄆ" to "mm", "ᆱᄒ" to "lmh", "ᆲ" to "p", "ᆲᄋ" to "lb", "ᆲᄂ" to "mn",
        "ᆲᄅ" to "mn", "ᆲᄆ" to "mm", "ᆲᄒ" to "lph", "ᆳ" to "t", "ᆳᄋ" to "ls", "ᆳᄂ" to "nn",
        "ᆳᄅ" to "nn", "ᆳᄆ" to "nm", "ᆳᄒ" to "lsh", "ᆴ" to "t", "ᆴᄋ" to "lt", "ᆴᄂ" to "nn",
        "ᆴᄅ" to "nn", "ᆴᄆ" to "nm", "ᆴᄒ" to "lth", "ᆵ" to "p", "ᆵᄋ" to "lp", "ᆵᄂ" to "mn",
        "ᆵᄅ" to "mn", "ᆵᄆ" to "mm", "ᆵᄒ" to "lph", "ᆶ" to "l", "ᆶᄋ" to "lh", "ᆶᄂ" to "ll",
        "ᆶᄅ" to "ll", "ᆶᄆ" to "lm", "ᆶᄒ" to "lh", "ᆷ" to "m", "ᆷᄅ" to "mn", "ᆸ" to "p",
        "ᆸᄋ" to "b", "ᆸᄂ" to "mn", "ᆸᄅ" to "mn", "ᆸᄆ" to "mm", "ᆸᄒ" to "ph", "ᆹ" to "p",
        "ᆹᄋ" to "ps", "ᆹᄂ" to "mn", "ᆹᄅ" to "mn", "ᆹᄆ" to "mm", "ᆹᄒ" to "psh", "ᆺ" to "t",
        "ᆺᄋ" to "s", "ᆺᄂ" to "nn", "ᆺᄅ" to "nn", "ᆺᄆ" to "nm", "ᆺᄒ" to "sh", "ᆻ" to "t",
        "ᆻᄋ" to "ss", "ᆻᄂ" to "tn", "ᆻᄅ" to "tn", "ᆻᄆ" to "nm", "ᆻᄒ" to "th", "ᆼ" to "ng",
        "ᆽ" to "t", "ᆽᄋ" to "j", "ᆽᄂ" to "nn", "ᆽᄅ" to "nn", "ᆽᄆ" to "nm", "ᆽᄒ" to "ch",
        "ᆾ" to "t", "ᆾᄋ" to "ch", "ᆾᄂ" to "nn", "ᆾᄅ" to "nn", "ᆾᄆ" to "nm", "ᆾᄒ" to "ch",
        "ᆿ" to "k", "ᆿᄋ" to "k", "ᆿᄂ" to "ngn", "ᆿᄅ" to "ngn", "ᆿᄆ" to "ngm", "ᆿᄒ" to "kh",
        "ᇀ" to "t", "ᇀᄋ" to "t", "ᇀᄂ" to "nn", "ᇀᄅ" to "nn", "ᇀᄆ" to "nm", "ᇀᄒ" to "th",
        "ᇁ" to "p", "ᇁᄋ" to "p", "ᇁᄂ" to "mn", "ᇁᄅ" to "mn", "ᇁᄆ" to "mm", "ᇁᄒ" to "ph",
        "ᇂ" to "t", "ᇂᄋ" to "h", "ᇂᄂ" to "nn", "ᇂᄅ" to "nn", "ᇂᄆ" to "mm", "ᇂᄒ" to "t",
        "ᇂᄀ" to "k",
    )

    private val devanagariMap: Map<String, String> = mapOf(
        "अ" to "a", "आ" to "aa", "इ" to "i", "ई" to "ee", "उ" to "u", "ऊ" to "oo",
        "ऋ" to "ri", "ए" to "e", "ऐ" to "ai", "ओ" to "o", "औ" to "au",
        "क" to "k", "ख" to "kh", "ग" to "g", "घ" to "gh", "ङ" to "ng",
        "च" to "ch", "छ" to "chh", "ज" to "j", "झ" to "jh", "ञ" to "ny",
        "ट" to "t", "ठ" to "th", "ड" to "d", "ढ" to "dh", "ण" to "n",
        "त" to "t", "थ" to "th", "द" to "d", "ध" to "dh", "न" to "n",
        "प" to "p", "फ" to "ph", "ब" to "b", "भ" to "bh", "म" to "m",
        "य" to "y", "र" to "r", "ल" to "l", "व" to "v",
        "श" to "sh", "ष" to "sh", "स" to "s", "ह" to "h",
        "क्ष" to "ksh", "त्र" to "tr", "ज्ञ" to "gy", "श्र" to "shr",
        "ा" to "aa", "ि" to "i", "ी" to "ee", "ु" to "u", "ू" to "oo",
        "ृ" to "ri", "े" to "e", "ै" to "ai", "ो" to "o", "ौ" to "au",
        "ं" to "n", "ः" to "h", "ँ" to "n", "़" to "", "्" to "",
        "०" to "0", "१" to "1", "२" to "2", "३" to "3", "४" to "4",
        "५" to "5", "६" to "6", "७" to "7", "८" to "8", "९" to "9",
        "ॐ" to "Om", "ऽ" to "",
        "क़" to "q", "ख़" to "kh", "ग़" to "g", "ज़" to "z", "ड़" to "r", "ढ़" to "rh", "फ़" to "f", "य़" to "y",
        "क\u093C" to "q", "ख\u093C" to "kh", "ग\u093C" to "g", "ज\u093C" to "z",
        "ड\u093C" to "r", "ढ\u093C" to "rh", "फ\u093C" to "f", "य\u093C" to "y",
    )

    private val gurmukhiMap: Map<String, String> = mapOf(
        "ੳ" to "o", "ਅ" to "a", "ੲ" to "e", "ਸ" to "s", "ਹ" to "h",
        "ਕ" to "k", "ਖ" to "kh", "ਗ" to "g", "ਘ" to "gh", "ਙ" to "ng",
        "ਚ" to "ch", "ਛ" to "chh", "ਜ" to "j", "ਝ" to "jh", "ਞ" to "ny",
        "ਟ" to "t", "ਠ" to "th", "ਡ" to "d", "ਢ" to "dh", "ਣ" to "n",
        "ਤ" to "t", "ਥ" to "th", "ਦ" to "d", "ਧ" to "dh", "ਨ" to "n",
        "ਪ" to "p", "ਫ" to "ph", "ਬ" to "b", "ਭ" to "bh", "ਮ" to "m",
        "ਯ" to "y", "ਰ" to "r", "ਲ" to "l", "ਵ" to "v", "ੜ" to "r",
        "ਸ਼" to "sh", "ਖ਼" to "kh", "ਗ਼" to "g", "ਜ਼" to "z", "ਫ਼" to "f", "ਲ਼" to "l",
        "ਾ" to "aa", "ਿ" to "i", "ੀ" to "ee", "ੁ" to "u", "ੂ" to "oo",
        "ੇ" to "e", "ੈ" to "ai", "ੋ" to "o", "ੌ" to "au",
        "ੰ" to "n", "ਂ" to "n", "ੱ" to "", "੍" to "", "਼" to "",
        "ੴ" to "Ek Onkar",
        "੦" to "0", "੧" to "1", "੨" to "2", "੩" to "3", "੪" to "4",
        "੫" to "5", "੬" to "6", "੭" to "7", "੮" to "8", "੯" to "9",
    )

    private val cyrillicMap: Map<String, String> = mapOf(
        "А" to "A", "Б" to "B", "В" to "V", "Г" to "G", "Ґ" to "G", "Д" to "D",
        "Ѓ" to "G", "Ђ" to "Đ", "Е" to "E", "Ё" to "Yo", "Є" to "Ye", "Ж" to "Zh",
        "З" to "Z", "Ѕ" to "Dz", "И" to "I", "І" to "I", "Ї" to "Yi", "Й" to "Y",
        "Ј" to "Y", "К" to "K", "Л" to "L", "Љ" to "Ly", "М" to "M", "Н" to "N",
        "Њ" to "Ny", "О" to "O", "П" to "P", "Р" to "R", "С" to "S", "Т" to "T",
        "Ћ" to "C", "У" to "U", "Ў" to "U", "Ф" to "F", "Х" to "Kh", "Ц" to "Ts",
        "Ч" to "Ch", "Џ" to "Dz", "Ш" to "Sh", "Щ" to "Shch", "Ъ" to "", "Ы" to "Y",
        "Ь" to "", "Э" to "E", "Ю" to "Yu", "Я" to "Ya",
        "а" to "a", "б" to "b", "в" to "v", "г" to "g", "ґ" to "g", "д" to "d",
        "ѓ" to "g", "ђ" to "đ", "е" to "e", "ё" to "yo", "є" to "ye", "ж" to "zh",
        "з" to "z", "ѕ" to "dz", "и" to "i", "і" to "i", "ї" to "yi", "й" to "y",
        "ј" to "y", "к" to "k", "л" to "l", "љ" to "ly", "м" to "m", "н" to "n",
        "њ" to "ny", "о" to "o", "п" to "p", "р" to "r", "с" to "s", "т" to "t",
        "ћ" to "c", "у" to "u", "ў" to "u", "ф" to "f", "х" to "kh", "ц" to "ts",
        "ч" to "ch", "џ" to "dz", "ш" to "sh", "щ" to "shch", "ъ" to "", "ы" to "y",
        "ь" to "", "э" to "e", "ю" to "yu", "я" to "ya",
        "Ғ" to "Gh", "Қ" to "Q", "Ң" to "Ng", "Ү" to "U", "Ұ" to "U", "Ҳ" to "Kh", "Ө" to "O",
        "ғ" to "gh", "қ" to "q", "ң" to "ng", "ү" to "u", "ұ" to "u", "ҳ" to "kh", "ө" to "o",
    )

    private val ukrainianMap = mapOf("Г" to "H", "г" to "h", "Ґ" to "G", "ґ" to "g", "Є" to "Ye", "є" to "ye", "І" to "I", "і" to "i", "Ї" to "Yi", "ї" to "yi")
    private val ukrainianSpecific = setOf('Ґ', 'ґ', 'Є', 'є', 'І', 'і', 'Ї', 'ї')
    private val serbianSpecific = setOf('Ђ', 'ђ', 'Ј', 'ј', 'Љ', 'љ', 'Њ', 'њ', 'Ћ', 'ћ', 'Џ', 'џ')
    private val serbianMap = mapOf("Ж" to "Ž", "Љ" to "Lj", "Њ" to "Nj", "Ц" to "C", "Ч" to "Č", "Џ" to "Dž", "Ш" to "Š", "Х" to "H", "ж" to "ž", "љ" to "lj", "њ" to "nj", "ц" to "c", "ч" to "č", "џ" to "dž", "ш" to "š", "х" to "h")

    fun romanize(text: String): String? {
        if (text.isBlank()) return null
        val out = when {
            hasKorean(text) -> romanizeKorean(text)
            hasKana(text) -> romanizeKana(text)
            hasDevanagari(text) -> romanizeMapped(text, devanagariMap)
            hasGurmukhi(text) -> romanizeGurmukhi(text)
            hasCyrillic(text) -> romanizeCyrillic(text)
            else -> null
        } ?: return null
        val cleaned = out.replace(Regex("\\s+"), " ").trim()
        return cleaned.takeIf { it.isNotEmpty() && it != text.trim() }
    }

    private fun hasKorean(text: String): Boolean = text.any { it in '\uAC00'..'\uD7A3' }
    private fun hasKana(text: String): Boolean = text.any { it in '\u3040'..'\u309F' || it in '\u30A0'..'\u30FF' }
    private fun hasDevanagari(text: String): Boolean = text.any { it in '\u0900'..'\u097F' }
    private fun hasGurmukhi(text: String): Boolean = text.any { it in '\u0A00'..'\u0A7F' }
    private fun hasCyrillic(text: String): Boolean = text.any { it in '\u0400'..'\u04FF' }

    private fun toKatakana(text: String): String = buildString(text.length) {
        for (c in text) {
            append(if (c in '\u3041'..'\u3096') (c.code + 0x60).toChar() else c)
        }
    }

    private fun romanizeKana(text: String): String {
        val katakana = toKatakana(text)
        val out = StringBuilder(katakana.length)
        var i = 0
        while (i < katakana.length) {
            if (i + 1 < katakana.length) {
                val pair = katakana.substring(i, i + 2)
                val mapped = kanaRomajiMap[pair]
                if (mapped != null) {
                    out.append(mapped)
                    i += 2
                    continue
                }
            }
            if (katakana[i] == 'ッ' && i + 1 < katakana.length) {
                val next = kanaRomajiMap[katakana[i + 1].toString()]?.firstOrNull()
                if (next != null) out.append(next)
                i += 1
                continue
            }
            val single = katakana[i].toString()
            out.append(kanaRomajiMap[single] ?: text[i])
            i += 1
        }
        return out.toString()
    }

    private fun romanizeKorean(text: String): String {
        val out = StringBuilder(text.length * 2)
        var prevFinal: String? = null
        for (c in text) {
            if (c in '\uAC00'..'\uD7A3') {
                val idx = c.code - 0xAC00
                val choIdx = idx / (21 * 28)
                val jungIdx = (idx % (21 * 28)) / 28
                val jongIdx = idx % 28
                val choChar = (0x1100 + choIdx).toChar().toString()
                val jungChar = (0x1161 + jungIdx).toChar().toString()
                val jongChar = if (jongIdx == 0) null else (0x11A7 + jongIdx).toChar().toString()
                if (prevFinal != null) {
                    out.append(hangulJong[prevFinal + choChar] ?: hangulJong[prevFinal] ?: prevFinal)
                }
                out.append(hangulCho[choChar] ?: choChar)
                out.append(hangulJung[jungChar] ?: jungChar)
                prevFinal = jongChar
            } else {
                if (prevFinal != null) {
                    out.append(hangulJong[prevFinal] ?: prevFinal)
                    prevFinal = null
                }
                out.append(c)
            }
        }
        if (prevFinal != null) {
            out.append(hangulJong[prevFinal] ?: prevFinal)
        }
        return out.toString()
    }

    private fun romanizeMapped(text: String, map: Map<String, String>): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (i + 1 < text.length) {
                val two = text.substring(i, i + 2)
                val mapped = map[two]
                if (mapped != null) {
                    sb.append(mapped)
                    i += 2
                    continue
                }
            }
            val one = text[i].toString()
            sb.append(map[one] ?: one)
            i += 1
        }
        return sb.toString()
    }

    private fun romanizeGurmukhi(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\u0A71') {
                if (i + 1 < text.length) {
                    val next = gurmukhiMap[text[i + 1].toString()]?.firstOrNull()
                    if (next != null) sb.append(next)
                }
                i += 1
                continue
            }
            if (i + 1 < text.length) {
                val two = text.substring(i, i + 2)
                val mapped = gurmukhiMap[two]
                if (mapped != null) {
                    sb.append(mapped)
                    i += 2
                    continue
                }
            }
            val one = ch.toString()
            sb.append(gurmukhiMap[one] ?: one)
            i += 1
        }
        return sb.toString()
    }

    private fun romanizeCyrillic(text: String): String {
        val isUkrainian = text.any { it in ukrainianSpecific }
        val isSerbian = text.any { it in serbianSpecific }
        val sb = StringBuilder(text.length)
        for (word in text.split(cyrillicWordSep).filter { it.isNotEmpty() }) {
            if (cyrillicPunct.matches(word) || word.isBlank()) {
                sb.append(word)
                continue
            }
            var i = 0
            while (i < word.length) {
                if (!isUkrainian && !isSerbian && i + 2 < word.length) {
                    val three = word.substring(i, i + 3)
                    if (three == "ого") { sb.append("ovo"); i += 3; continue }
                    if (three == "Ого") { sb.append("Ovo"); i += 3; continue }
                    if (three == "его") { sb.append("evo"); i += 3; continue }
                    if (three == "Его") { sb.append("Evo"); i += 3; continue }
                }
                val ch = word[i].toString()
                if (!isUkrainian && !isSerbian && (ch == "е" || ch == "Е") && i == 0) {
                    sb.append(if (ch == "е") "ye" else "Ye")
                } else {
                    val mapped = when {
                        isUkrainian -> ukrainianMap[ch] ?: cyrillicMap[ch]
                        isSerbian -> serbianMap[ch] ?: cyrillicMap[ch]
                        else -> cyrillicMap[ch]
                    }
                    sb.append(mapped ?: ch)
                }
                i += 1
            }
        }
        return sb.toString()
    }
}
