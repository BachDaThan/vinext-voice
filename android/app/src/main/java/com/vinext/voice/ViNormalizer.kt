package com.vinext.voice

import java.text.Normalizer

/**
 * Vietnamese text normalizer: numbers, dates, times, money, units,
 * abbreviations and symbols become lowercase Vietnamese words, and punctuation
 * is reduced to `. , ? !`.
 *
 * This matters for more than nicer reading: in sea-g2p's phoneme alphabet the
 * digits ARE the tone marks, so a raw "25" would reach the model as two stray
 * tones. No digit may survive [normalize].
 *
 * sea-g2p's own normalizer is a closed Rust core, so this is an independent
 * rule set checked against its output (NormalizerVectorsTest). Where sea-g2p
 * reads something a Vietnamese listener would not say ("50k" -> "năm mươi ca")
 * this class deliberately differs; those cases are pinned in the same test.
 */
object ViNormalizer {

    /** Acting tags the VieNeu models know, as private-use characters. */
    const val CUE_LAUGH = '\uE001'
    const val CUE_SIGH = '\uE002'
    const val CUE_THROAT = '\uE003'

    // Token boundaries. `\b` is avoided: the JVM and Android's ICU engine
    // disagree about it on accented letters.
    private const val L = "(?<![\\p{L}\\d])"
    private const val R = "(?![\\p{L}\\d])"
    private const val NUM = "(?:${ViNumbers.PATTERN})"
    private const val DASH = "\\s?[-–—]\\s?"

    private fun rx(p: String, ignoreCase: Boolean = false) =
        if (ignoreCase) Regex(p, RegexOption.IGNORE_CASE) else Regex(p)

    // ------------------------------------------------------------ cues

    private val CUES = listOf(
        rx("\\[(?:cười|chuckle)\\]", true) to " $CUE_LAUGH ",
        rx("\\[(?:thở dài|sigh)\\]", true) to " $CUE_SIGH ",
        rx("\\[(?:hắng giọng|clear throat)\\]", true) to " $CUE_THROAT ",
        rx("\\[khóc nhẹ\\]", true) to " ", // no such cue in the models
    )

    // --------------------------------------------------- abbreviations

    private val ABBREVIATIONS: List<Pair<Regex, String>> = listOf(
        rx("${L}TP\\.?\\s?HCM$R") to "thành phố hồ chí minh",
        rx("$L(?:TP|Tp)\\.\\s?(?=\\p{Lu})") to "thành phố ",
        rx("${L}v\\.v(?:\\.{1,3}|…)?(?=\\s*(?:$|\\p{Lu}))") to "vân vân.",
        rx("${L}v\\.v(?:\\.{1,3}|…)?") to "vân vân",
        rx("${L}Q\\.\\s?(?=\\d)") to "quận ",
        rx("${L}P\\.\\s?(?=\\d)") to "phường ",
        rx("$L[Ll][Vv]\\.?\\s?(?=\\d)") to "lê ve ",
    ) + mapOf(
        "UBND" to "uỷ ban nhân dân", "HĐND" to "hội đồng nhân dân",
        "THPT" to "trung học phổ thông", "THCS" to "trung học cơ sở",
        "ĐHQG" to "đại học quốc gia", "CSGT" to "cảnh sát giao thông",
        "CLB" to "câu lạc bộ", "HLV" to "huấn luyện viên",
        "VN" to "việt nam", "TV" to "ti vi", "CO2" to "xê ô hai", "IT" to "ai ti", "EXP" to "e ích pê", "H2O" to "hát hai ô",
        "OK" to "ô kê", "CEO" to "xi i ô", "USA" to "u ét ây",
        "VIP" to "víp", "USD" to "đô la", "VNĐ" to "việt nam đồng",
        "VND" to "việt nam đồng", "EUR" to "ơ rô",
    ).map { (k, v) -> rx("$L$k$R") to v }

    /** Must run before sentence splitting: "TP. HCM" is not two sentences. */
    fun expandAbbreviations(text: String): String =
        ABBREVIATIONS.fold(nfc(text)) { t, (re, to) -> re.replace(t, to) }.let {
            // "AI" is also the word "ai" (who) in an ALL-CAPS line.
            if (it.any(Char::isLowerCase)) AI.replace(it, "ây ai") else it
        }

    private val AI = rx("${L}AI$R")

    // ------------------------------------------------------- loanwords

    private val LOANWORDS: List<Pair<Regex, String>> = mapOf(
        "iphone" to "ai phôn", "ipad" to "ai pát", "wifi" to "oai phai",
        "wi-fi" to "oai phai", "email" to "i meo", "facebook" to "phây búc",
        "google" to "gu gồ", "youtube" to "diu túp", "internet" to "in tơ nét",
        "online" to "on lai", "offline" to "óp lai", "video" to "vi đê ô",
        "app" to "áp", "game" to "ghêm", "web" to "uép", "website" to "uép xai",
        "ok" to "ô kê", "laptop" to "láp tóp", "robot" to "rô bốt",
        "smartphone" to "sờ mát phôn", "windows" to "uyn đâu",
        "android" to "an đroi", "tiktok" to "tíc tóc", "zalo" to "da lô",
    ).map { (k, v) -> rx("$L${Regex.escape(k)}$R", true) to v }

    /** Vietnamese-style readings for common English words (no English G2P yet). */
    fun readLoanwords(text: String): String =
        LOANWORDS.fold(text) { t, (re, to) -> re.replace(t, to) }

    // ----------------------------------------------------- dates, time

    private val DMY = rx("(?:([Nn]gày)\\s+)?(?<![\\d/.,-])(\\d{1,2})([/.-])(\\d{1,2})\\3(\\d{4})(?![\\d/-]|[.,]\\d)")
    private val YMD = rx("(?:([Nn]gày)\\s+)?(?<![\\d/.,-])(\\d{4})-(\\d{1,2})-(\\d{1,2})(?![\\d/-])")
    private val DM = rx("([Nn]gày|[Mm]ùng|[Mm]ồng)\\s+(\\d{1,2})/(\\d{1,2})(?![\\d/])")
    private val MY = rx("(?:([Tt]háng)\\s+)?(?<![\\d/.,-])(\\d{1,2})/(\\d{4})(?![\\d/])")
    private val CLOCK = rx("(?<![\\d:])(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?![\\d:])(?:\\s+phút$R)?")
    private val HOUR = rx("$L(\\d{1,2})[hH](\\d{1,2})?(?:['’]|\\s?(?:ph|phút)$R)?(?![\\p{L}\\d])")
    private val HOUR_RANGE = rx("$L(\\d{1,2}[hH]\\d{0,2}|\\d{1,2}:\\d{2})$DASH(?=\\d{1,2}(?:[hH]|:\\d{2}))")

    private fun n(s: String) = ViNumbers.cardinal(s.toLong())

    private fun validDay(d: Int, m: Int) =
        m in 1..12 && d in 1..(if (m == 2) 29 else if (m in setOf(4, 6, 9, 11)) 30 else 31)

    private fun date(m: MatchResult, d: String, mo: String, y: String): String =
        if (!validDay(d.toInt(), mo.toInt())) {
            m.value.replace('-', '/').replace('.', '/')
        } else {
            "${m.groupValues[1].ifEmpty { "ngày" }} ${n(d)} tháng ${month(mo)} năm ${n(y)}"
        }

    private fun month(m: String) = if (m.toInt() == 4) "tư" else n(m)

    private fun datesAndTimes(text: String): String {
        var t = text
        t = DMY.replace(t) { m -> date(m, m.groupValues[2], m.groupValues[4], m.groupValues[5]) }
        t = YMD.replace(t) { m -> date(m, m.groupValues[4], m.groupValues[3], m.groupValues[2]) }
        t = DM.replace(t) { m ->
            val (word, d, mo) = m.destructured
            if (validDay(d.toInt(), mo.toInt())) "$word ${n(d)} tháng ${month(mo)}" else m.value
        }
        t = MY.replace(t) { m ->
            val (word, mo, y) = m.destructured
            if (mo.toInt() in 1..12) "${word.ifEmpty { "tháng" }} ${month(mo)} năm ${n(y)}" else m.value
        }
        t = HOUR_RANGE.replace(t, "$1 đến ")
        t = CLOCK.replace(t) { m ->
            val (h, mi, s) = m.destructured
            if (h.toInt() > 24 || mi.toInt() > 59) {
                "${h}, $mi"
            } else {
                "${n(h)} giờ ${n(mi)} phút" + if (s.isEmpty()) "" else " ${n(s)} giây"
            }
        }
        t = HOUR.replace(t) { m ->
            val (h, mi) = m.destructured
            "${n(h)} giờ" + if (mi.isEmpty()) "" else " ${n(mi)} phút"
        }
        return t
    }

    // ---------------------------------------------------------- phones

    private val PHONE_INTL = rx("(?<![\\d+])\\+(\\d{2})[ .]?(\\d{2,3})[ .]?(\\d{3})[ .]?(\\d{3,4})(?!\\d)")
    private val PHONE = rx("(?<![\\d.,])(0\\d{2,3})[ .](\\d{3})[ .](\\d{3,4})(?![\\d])")
    private val HOTLINE = rx("(?<!\\d)(1[89]00)[ .]?(\\d{4,6})(?!\\d)")

    private fun phones(text: String): String {
        var t = PHONE_INTL.replace(text) { m ->
            "cộng " + m.groupValues.drop(1).joinToString(", ") { ViNumbers.digits(it) }
        }
        for (re in listOf(PHONE, HOTLINE)) {
            t = re.replace(t) { m ->
                m.groupValues.drop(1).joinToString(", ") { ViNumbers.digits(it) }
            }
        }
        return t
    }

    // -------------------------------------------------- roman numerals

    private val ROMAN = rx(
        "$L(chương|phần|quyển|tập|hồi|thế kỷ|thế kỉ|mục|khoá|khóa|lần|kỳ|kì|cấp|bài|điều|thứ|đại hội)" +
            "(\\s+)([IVXLC]+)$R", true,
    )
    private val ROMAN_NAME = rx("$L(\\p{Lu}\\p{Ll}+\\s+)([IVX]{2,})$R")
    private val ROMAN_VALID = rx("(?=.)C{0,3}(?:XC|XL|L?X{0,3})(?:IX|IV|V?I{0,3})")

    private fun roman(s: String): Int? {
        if (!ROMAN_VALID.matches(s)) return null
        val values = s.map { mapOf('I' to 1, 'V' to 5, 'X' to 10, 'L' to 50, 'C' to 100).getValue(it) }
        return values.indices.sumOf { i ->
            if (i + 1 < values.size && values[i] < values[i + 1]) -values[i] else values[i]
        }
    }

    private fun romanNumerals(text: String): String {
        val t = ROMAN.replace(text) { m ->
            // IGNORE_CASE is for the keyword; "phần i" is not a numeral.
            val v = roman(m.groupValues[3]) ?: return@replace m.value
            "${m.groupValues[1]}${m.groupValues[2]}$v"
        }
        return ROMAN_NAME.replace(t) { m ->
            roman(m.groupValues[2])?.let { "${m.groupValues[1]}$it" } ?: m.value
        }
    }

    // ------------------------------------------------ units and money

    private val MONEY_PREFIX = rx("([\$€£¥])\\s?($NUM)")
    private val CURRENCY = mapOf('$' to "đô la", '€' to "ơ rô", '£' to "bảng anh", '¥' to "yên")

    private val UNITS: List<Pair<Regex, String>> = listOf(
        "km/h" to "ki lô mét trên giờ", "m/s" to "mét trên giây",
        "km2" to "ki lô mét vuông", "km²" to "ki lô mét vuông",
        "m2" to "mét vuông", "m²" to "mét vuông", "m3" to "mét khối", "m³" to "mét khối",
        "kg" to "ki lô gam", "mg" to "mi li gam", "g" to "gam",
        "km" to "ki lô mét", "cm" to "xen ti mét", "mm" to "mi li mét",
        "dm" to "đề xi mét", "m" to "mét", "ha" to "héc ta",
        "ml" to "mi li lít", "l" to "lít",
        "GB" to "gi ga bai", "MB" to "mê ga bai", "TB" to "tê ra bai", "KB" to "ki lô bai",
        "kWh" to "ki lô oát giờ", "kW" to "ki lô oát", "W" to "oát", "V" to "vôn",
        "Hz" to "héc", "s" to "giây",
        "°C" to "độ xê", "℃" to "độ xê", "°F" to "độ ép", "°" to "độ",
        "đ" to "đồng", "₫" to "đồng", "\\$" to "đô la", "€" to "ơ rô",
        "k" to "nghìn", "tr" to "triệu", "'" to "phút",
        "%" to "phần trăm", "‰" to "phần nghìn",
    ).map { (u, w) -> rx("(\\d)\\s?$u(?![\\p{L}\\d/])") to "$1 $w" }

    private val METRE_TAIL = rx("(\\d)m(?=\\d{2}$R)")
    private val BARE_UNITS = listOf(
        rx("${L}km/h$R") to "ki lô mét trên giờ", rx("${L}kg$R") to "ki lô gam",
        rx("${L}km$R") to "ki lô mét", rx("${L}cm$R") to "xen ti mét",
        rx("${L}mm$R") to "mi li mét",
    )
    private val DEGREE_C = rx("${L}độ C$R")
    private val DEGREE_F = rx("${L}độ F$R")

    private fun units(text: String): String {
        var t = MONEY_PREFIX.replace(text) { m ->
            "${m.groupValues[2]} ${CURRENCY.getValue(m.groupValues[1][0])}"
        }
        t = METRE_TAIL.replace(t, "$1 mét ")
        for ((re, to) in UNITS) t = re.replace(t, to)
        for ((re, to) in BARE_UNITS) t = re.replace(t, to)
        return DEGREE_F.replace(DEGREE_C.replace(t, "độ xê"), "độ ép")
    }

    // --------------------------------------------- operators, numbers

    private val SCORE = rx("(tỉ số|tỷ số|thắng|thua|hoà|hòa|dẫn)(\\s+)(\\d{1,2})$DASH(\\d{1,2})(?![\\d-])", true)
    private val DASH_LIST = rx("(?<![\\d-])\\d+(?:-\\d+){2,}(?![\\d-])")
    private val RANGE = rx("(?<![\\d/-])($NUM)(%?)$DASH(?=\\d)")
    private val MINUS = rx("(^|[\\s(])[-–−](?=\\d)")
    private val PLUS_NUM = rx("\\+\\s?(?=\\d)")
    private val NUM_PLUS = rx("(\\d)\\+(?!\\d)")
    private val FRACTION = rx("(\\d)\\s?/\\s?(?=\\d)")
    private val POWER = rx("(\\d)\\^(?=\\d)")
    private val ORDINAL_4 = rx("$L(thứ|hạng)(\\s+)4$R", true)
    private val NUMBER = rx(NUM)
    private val LETTER_DIGIT = rx("(?<=\\p{L})(?=\\d)")
    private val DIGIT_LETTER = rx("(?<=\\d)(?=\\p{L})")

    private fun operators(text: String): String {
        var t = SCORE.replace(text, "$1$2$3 $4")
        t = DASH_LIST.replace(t) { it.value.replace("-", ", ") }
        t = RANGE.replace(t, "$1$2 đến ")
        t = MINUS.replace(t, "$1âm ")
        t = PLUS_NUM.replace(t, " cộng ")
        t = NUM_PLUS.replace(t, "$1 cộng ")
        t = POWER.replace(t, "$1 mũ ")
        t = FRACTION.replace(t, "$1 trên ")
        return t
    }

    private fun symbols(text: String): String {
        var t = text
        for ((from, to) in SYMBOLS) t = t.replace(from, to)
        t = rx("~\\s?(?=\\d)").replace(t, " khoảng ")
        t = rx(">\\s?(?=\\d)").replace(t, " lớn hơn ")
        return rx("<\\s?(?=\\d)").replace(t, " nhỏ hơn ")
    }

    private val SYMBOLS = listOf(
        "&" to " và ", "+" to " cộng ", "=" to " bằng ", "≥" to " lớn hơn hoặc bằng ",
        "≤" to " nhỏ hơn hoặc bằng ", "≈" to " xấp xỉ ", "×" to " nhân ", "÷" to " chia ",
        "@" to " a còng ", "π" to " pi ", "√" to " căn bậc hai ",
    )

    // --------------------------------------------------------- letters

    private val LETTER_NAMES = mapOf(
        'a' to "a", 'b' to "bê", 'c' to "xê", 'd' to "đê", 'đ' to "đê", 'e' to "e",
        'f' to "ép", 'g' to "gờ", 'h' to "hát", 'i' to "i", 'j' to "di", 'k' to "ca",
        'l' to "lờ", 'm' to "mờ", 'n' to "nờ", 'o' to "ô", 'p' to "pê", 'q' to "quy",
        'r' to "rờ", 's' to "ét", 't' to "tê", 'u' to "u", 'v' to "vê",
        'w' to "vê kép", 'x' to "ích", 'y' to "y", 'z' to "dét",
    )
    private val ACRONYM = rx("$L[A-ZĐ]{2,6}$R")
    private val CONSONANT = rx("$L[b-df-hj-np-tv-xzB-DF-HJ-NP-TV-XZ]$R")
    private val VOWELS = "AEIOUY".toSet()

    private fun spell(s: String) =
        s.lowercase().mapNotNull { LETTER_NAMES[it] }.joinToString(" ")

    private fun letters(text: String): String {
        // Every Vietnamese word has a vowel, so this is safe on ALL-CAPS lines.
        val t = ACRONYM.replace(text) { m ->
            if (m.value.none { it in VOWELS }) spell(m.value) else m.value
        }
        return CONSONANT.replace(t) { spell(it.value) }
    }

    // ----------------------------------------------------- punctuation

    private val SCHEME = rx("$L(?:https?://)?(?:www\\.)?(?=[a-z0-9-]+\\.[a-z]{2,})", true)
    private val EMAIL_AT = rx("(?<=[A-Za-z0-9])@(?=[A-Za-z0-9])")
    private val DOMAIN = rx("(?<![\\p{L}\\d.])[A-Za-z][A-Za-z0-9-]*(?:\\.[a-z]{2,})+(?![\\p{L}\\d])")
    private val APOSTROPHE = rx("(?<=\\p{L})['’‘](?=\\p{L})")
    private val QUOTES = rx("[\"“”„«»‹›「」『』()\\[\\]\\{\\}'‘’:;]")
    private val ELLIPSIS = rx("…|\\.{2,}")
    private val DASH_BREAK = rx("(?:^|\\s)[-–—]+(?=\\s|$)|[–—]")
    private val PUNCT_RUN = rx("\\s*[.,!?](?:\\s*[.,!?])*")
    private val LEADING = rx("^[\\s.,!?]+")
    private val SPACES = rx("\\s+")

    private fun punctuation(text: String): String {
        var t = ELLIPSIS.replace(text, ". ")
        t = QUOTES.replace(t, " , ")
        t = DASH_BREAK.replace(t, " , ")
        val kept = StringBuilder(t.length)
        for (ch in t) kept.append(if (isSpoken(ch)) ch else ' ')
        t = PUNCT_RUN.replace(kept) { m ->
            (m.value.firstOrNull { it == '.' || it == '?' || it == '!' } ?: ',') + " "
        }
        t = SPACES.replace(LEADING.replace(t, ""), " ").trim().trimEnd(',')
        return if (t.any { it.isLetter() || it in CUE_LAUGH..CUE_THROAT }) t else ""
    }

    /** Latin letters (incl. all Vietnamese ones), cues and `. , ? !` survive. */
    private fun isSpoken(ch: Char): Boolean = when (ch) {
        '.', ',', '?', '!' -> true
        in CUE_LAUGH..CUE_THROAT -> true
        else -> ch.isLetter() && (ch.code < 0x250 || ch.code in 0x1E00..0x1EFF)
    }

    // ------------------------------------------------------------- API

    private fun nfc(text: String) = Normalizer.normalize(text, Normalizer.Form.NFC)

    fun normalize(text: String, loanwords: Boolean = true): String {
        var t = expandAbbreviations(text).replace('\u00A0', ' ').replace('\u202F', ' ')
        for ((re, to) in CUES) t = re.replace(t, to)
        t = SCHEME.replace(APOSTROPHE.replace(t, ""), "")
        t = EMAIL_AT.replace(t, " at ")
        t = DOMAIN.replace(t) { it.value.replace(".", " dot ") }
        if (loanwords) t = readLoanwords(t)
        t = datesAndTimes(t)
        t = phones(t)
        t = romanNumerals(t)
        t = operators(t)
        t = units(t)
        t = symbols(t)
        t = ORDINAL_4.replace(t, "$1$2tư")
        t = DIGIT_LETTER.replace(LETTER_DIGIT.replace(t, " "), " ")
        t = letters(t)
        t = NUMBER.replace(t) { ViNumbers.read(it.value) }
        return punctuation(t).lowercase()
    }
}
