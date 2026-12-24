package com.vinext.voice.g2p

/** Japanese numbers with their counters, as katakana: 3本 -> サンボン. */
internal object JapaneseNumbers {

    private val DIGITS = listOf("ゼロ", "イチ", "ニ", "サン", "ヨン", "ゴ", "ロク", "ナナ", "ハチ", "キュー")
    private val BIG = listOf("", "マン", "オク", "チョー", "ケー")
    private const val KANJI = "〇一二三四五六七八九"
    private const val SCALE = "十百千万億兆"

    /** Counter -> (sound, type). k, s, t, h: 1, 6, 8 and 10 may double the
     * consonant; h: ハ becomes パ or バ. f is フン and ハク: 3 also takes プ. */
    private val COUNTERS: List<Triple<String, String, Char>> = listOf(
        "時間 ジカン -", "分間 フンカン f", "日間 ニチカン -", "年間 ネンカン -", "週間 シューカン s", "か月 カゲツ k",
        "ヶ月 カゲツ k", "カ月 カゲツ k", "ヵ月 カゲツ k", "箇月 カゲツ k", "か国 カコク k", "ヶ国 カコク k", "カ国 カコク k",
        "ページ ページ -", "パーセント パーセント -", "ドル ドル -", "メートル メートル -", "キロ キロ k", "グラム グラム -",
        "人 ニン -", "日 ニチ -", "月 ガツ -", "時 ジ -", "年 ネン -", "分 フン f", "秒 ビョー -", "回 カイ k", "個 コ k",
        "階 カイ k", "歳 サイ s", "才 サイ s", "冊 サツ s", "頭 トー t", "点 テン t", "着 チャク t", "匹 ヒキ h", "本 ホン h",
        "杯 ハイ h", "泊 ハク f", "番 バン -", "枚 マイ -", "台 ダイ -", "度 ド -", "倍 バイ -", "名 メー -", "円 エン -",
        "軒 ケン k", "件 ケン k", "つ ツ -", "% パーセント -", "℃ ド -",
    ).map { line -> line.split(' ').let { Triple(it[0], it[1], it[2][0]) } }

    private val NATIVE = listOf("ヒト", "フタ", "ミッ", "ヨッ", "イツ", "ムッ", "ナナ", "ヤッ", "ココノ")
    private val DAYS = listOf(
        "ツイタチ", "フツカ", "ミッカ", "ヨッカ", "イツカ", "ムイカ", "ナノカ", "ヨーカ", "ココノカ", "トーカ",
    )
    private val NUMBER = Regex("(\\d+)(?:\\.(\\d+))?")
    private val WRITTEN = Regex("[$KANJI$SCALE]{2,}(?![屋代嵐鈴])")

    /** Dates, times, money and separators in a form [read] understands. */
    fun prepare(text: String): String = text
        .replace(Regex("(?<=\\d),(?=\\d{3})"), "")
        .replace(Regex("(\\d{4})[/-](\\d{1,2})[/-](\\d{1,2})(?!\\d)"), "$1年$2月$3日")
        .replace(Regex("(?<!\\d)(\\d{1,2}):00(?!\\d)"), "$1時")
        .replace(Regex("(?<!\\d)(\\d{1,2}):(\\d{2})(?!\\d)"), "$1時$2分")
        .replace(Regex("[¥\\\\](\\d+)"), "$1円")
        .replace(Regex("[$](\\d+)"), "$1ドル")
        .replace(Regex("(?<=\\d)°C"), "℃")
        .replace(Regex("(?<=[\\d%])\\s*[~〜～–-]\\s*(?=\\d)"), "から")
        .replace(Regex("(?<![\\dA-Za-z])[-−](?=\\d)"), "マイナス")

    fun startsAt(text: String, at: Int): Boolean =
        text[at] in '0'..'9' || (text[at - 1] !in KANJI + SCALE && written(text, at) != null)

    /** A number written with kanji units, as its end and value. */
    private fun written(text: String, at: Int): Pair<Int, Long>? {
        if (at >= text.length || text[at] !in KANJI && text[at] !in "十百千") return null
        val s = WRITTEN.matchAt(text, at)?.value ?: return null
        val end = at + s.length
        val counted = COUNTERS.any { text.startsWith(it.first, end) }
        if (s.none { it in "百千万億兆" } && !(counted && '十' in s)) return null
        var total = 0L
        var part = 0L
        var digit = 0L
        for (c in s) {
            val d = KANJI.indexOf(c)
            when {
                d >= 0 -> digit = digit * 10 + d
                c in "十百千" -> {
                    part += maxOf(digit, 1) * when (c) { '十' -> 10; '百' -> 100; else -> 1000 }
                    digit = 0
                }
                else -> {
                    total += (part + digit) * when (c) { '万' -> 10_000L; '億' -> 100_000_000L; else -> 1_000_000_000_000L }
                    part = 0
                    digit = 0
                }
            }
        }
        return end to total + part + digit
    }

    /** The number at [at] with its counter: where it ends and its katakana. */
    fun read(text: String, at: Int): Pair<Int, String>? {
        val digits = NUMBER.matchAt(text, at)
        var end: Int
        val n: Long
        if (digits != null) {
            end = digits.range.last + 1
            val (whole, fraction) = digits.destructured
            if (whole.length > 16 || whole.length > 1 && whole[0] == '0') return end to spell(whole)
            if (fraction.isNotEmpty()) {
                val counter = COUNTERS.firstOrNull { text.startsWith(it.first, end) && it.first != "つ" }
                val sound = number(whole.toLong()) + "テン" + spell(fraction)
                return end + (counter?.first?.length ?: 0) to sound + (counter?.second ?: "")
            }
            n = whole.toLong()
            // 5千, 3万
            if (end < text.length && text[end] in "万億兆") {
                val unit = BIG["万億兆".indexOf(text[end]) + 1]
                end++
                val rest = read(text, end)?.takeIf { text[end] in '0'..'9' }
                if (rest != null) return rest.first to number(n) + unit + rest.second
                val counter = COUNTERS.firstOrNull { text.startsWith(it.first, end) && it.first != "つ" }
                return end + (counter?.first?.length ?: 0) to number(n) + unit + (counter?.second ?: "")
            }
        } else {
            val w = written(text, at) ?: return null
            end = w.first
            n = w.second
        }
        val counter = COUNTERS.firstOrNull { text.startsWith(it.first, end) } ?: return end to number(n)
        if (counter.first == "つ" && n !in 1..9) return end to number(n)
        val inDate = text.getOrNull(at - 1) == '月' || n > 1
        return end + counter.first.length to counted(n, counter, inDate)
    }

    private fun spell(digits: String) = digits.map { DIGITS[it - '0'] }.joinToString("")

    fun number(n: Long): String {
        if (n == 0L) return DIGITS[0]
        val out = StringBuilder()
        for (group in 4 downTo 0) {
            var unit = 1L
            repeat(group) { unit *= 10_000 }
            val part = (n / unit % 10_000).toInt()
            if (part == 0) continue
            var sound = small(part, alone = group == 0)
            if (group == 3) {
                val doubled = part % 10 == 1 || part % 10 == 8 || part % 100 == 10
                if (doubled) sound = sound.dropLast(1) + "ッ"
            }
            out.append(sound).append(BIG[group])
        }
        return out.toString()
    }

    private fun small(n: Int, alone: Boolean): String {
        val (thousands, hundreds) = n / 1000 to n / 100 % 10
        return when (thousands) {
            0 -> ""
            1 -> if (alone) "セン" else "イッセン"
            3 -> "サンゼン"
            8 -> "ハッセン"
            else -> DIGITS[thousands] + "セン"
        } + when (hundreds) {
            0 -> ""
            1 -> "ヒャク"
            3 -> "サンビャク"
            6 -> "ロッピャク"
            8 -> "ハッピャク"
            else -> DIGITS[hundreds] + "ヒャク"
        } + when (val tens = n / 10 % 10) {
            0 -> ""
            1 -> "ジュー"
            else -> DIGITS[tens] + "ジュー"
        } + if (n % 10 == 0) "" else DIGITS[n % 10]
    }

    private fun counted(n: Long, counter: Triple<String, String, Char>, inDate: Boolean): String {
        val (written, sound, type) = counter
        val last = (n % 10).toInt()
        val head = number(n)
        fun ending(from: String, to: String) = if (last == 0) head else head.removeSuffix(from) + to
        when (written) {
            "つ" -> return NATIVE[last - 1] + "ツ"
            "人" -> if (n in 1..2) return listOf("ヒトリ", "フタリ")[last - 1]
            "日" -> {
                if (n == 1L && !inDate) return "イチニチ"
                if (n in 1..10) return DAYS[n.toInt() - 1]
                if (n == 14L || n == 24L) return ending("ヨン", "ヨッカ")
                if (n == 20L) return "ハツカ"
                if (last == 7) return ending("ナナ", "シチ") + sound
                if (last == 9) return ending("キュー", "ク") + sound
            }
            "月" -> when (last) {
                4 -> return ending("ヨン", "シ") + sound
                7 -> return ending("ナナ", "シチ") + sound
                9 -> return ending("キュー", "ク") + sound
            }
            "時", "時間" -> when (last) {
                7 -> return ending("ナナ", "シチ") + sound
                9 -> return ending("キュー", "ク") + sound
            }
        }
        if (last == 4 && written in listOf("人", "年", "年間", "時", "時間", "円")) return ending("ヨン", "ヨ") + sound

        val double = when {
            n == 0L -> false
            last == 1 || last == 8 -> type != '-'
            last == 6 -> type in "khf"
            last == 0 && n % 100 != 0L -> type != '-'
            last == 0 && n % 1000 != 0L -> type in "khf"
            else -> false
        }
        val start = if (double) head.dropLast(1) + "ッ" else head
        val tail = when {
            type == 'k' && last == 3 && written in listOf("階", "軒") -> if (written == "階") "ガイ" else "ゲン"
            type !in "hf" -> sound
            double || (type == 'f' && last in 3..4) -> voiced(sound, 2)
            type == 'h' && (last == 3 || n % 10_000 == 0L && n > 0 || head.endsWith("セン")) -> voiced(sound, 1)
            else -> sound
        }
        return start + tail
    }

    /** ハ -> バ (by 1) or パ (by 2); フン -> プン. */
    private fun voiced(sound: String, by: Int) = (sound[0] + by) + sound.drop(1)
}
