package com.vinext.voice.g2p

import kotlin.math.ln

/**
 * Mandarin to Kokoro phonemes, following misaki's zh.py (MIT): words from the
 * jieba dictionary, their pinyin from pypinyin, then IPA with tone arrows.
 */
class ChineseG2p(private val dictionary: SortedLines, private val latin: (String) -> String) : G2p {

    override fun convert(text: String): String {
        var t = ChineseNumbers.spell(text)
        for ((from, to) in PUNCTUATION) t = t.replace(from, to)
        val out = StringBuilder()
        for (run in RUN.findAll(t)) {
            when {
                run.groupValues[1].isNotEmpty() -> out.append(words(run.value).joinToString(" ", transform = ::ipa))
                run.groupValues[2].isNotEmpty() -> out.append(' ').append(latin(run.value.trim())).append(' ')
                else -> out.append(run.value)
            }
        }
        return out.replace(Regex("\\s+"), " ").trim()
    }

    /** The most probable split into dictionary words, as jieba does it. */
    private fun words(text: String): List<String> {
        val best = DoubleArray(text.length + 1)
        val end = IntArray(text.length)
        for (i in text.indices.reversed()) {
            best[i] = Double.NEGATIVE_INFINITY
            for (j in i + 1..minOf(text.length, i + MAX_WORD)) {
                val count = dictionary[text.substring(i, j)]?.substringBefore(' ')?.toInt()
                    ?: if (j == i + 1) 0 else continue
                val score = ln(maxOf(count, 1).toDouble()) - LOG_TOTAL + best[j]
                if (score > best[i]) {
                    best[i] = score
                    end[i] = j
                }
            }
        }
        return generateSequence(0) { end[it] }.takeWhile { it < text.length }.map { text.substring(it, end[it]) }.toList()
    }

    private fun ipa(word: String): String {
        val readings = dictionary[word]?.split(' ')?.drop(1)?.takeIf { it.isNotEmpty() }
            ?: word.mapNotNull { dictionary[it.toString()]?.substringAfter(' ') }
        return readings.joinToString("") { pinyin ->
            dictionary[pinyin.dropLast(1)].orEmpty().replace("0", TONES[pinyin.last() - '1'])
        }
    }

    private companion object {
        const val MAX_WORD = 8

        /** Words in the corpus behind the jieba counts. */
        val LOG_TOTAL = ln(60_101_967.0)
        val TONES = listOf("→", "↗", "↓", "↘", "")
        val RUN = Regex("([\\u4E00-\\u9FFF]+)|([A-Za-z][A-Za-z' -]*)|[^A-Za-z\\u4E00-\\u9FFF]+")
        val PUNCTUATION = listOf(
            "、" to ", ", "，" to ", ", "。" to ". ", "．" to ". ", "！" to "! ", "：" to ": ", "；" to "; ",
            "？" to "? ", "«" to " “", "»" to "” ", "《" to " “", "》" to "” ", "「" to " “", "」" to "” ",
            "【" to " “", "】" to "” ", "（" to " (", "）" to ") ",
        )
    }
}

/** Digits in Mandarin text. */
internal object ChineseNumbers {

    private const val DIGITS = "零一二三四五六七八九"
    private val SMALL = listOf("", "十", "百", "千")
    private val BIG = listOf("", "万", "亿", "万亿")
    private const val N = "\\d+(?:\\.\\d+)?"

    fun spell(text: String): String {
        var t = text.map { if (it in '０'..'９') '0' + (it - '０') else it }.joinToString("")
            .replace('％', '%').replace(Regex("(?<=\\d),(?=\\d{3})"), "")
        fun sub(pattern: String, by: (List<String>) -> String) {
            t = Regex(pattern).replace(t) { by(it.groupValues) }
        }
        sub("(\\d{2,4})(?=\\s*年)") { digits(it[1]) }
        sub("(\\d{1,2}):(\\d{2})(?!\\d)") { m ->
            number(m[1]) + "点" + if (m[2] == "00") "" else (if (m[2][0] == '0') "零" else "") + number(m[2]) + "分"
        }
        sub("(\\d+)/(\\d+)") { number(it[2]) + "分之" + number(it[1]) }
        sub("($N)\\s*[-–—~～]\\s*(?=$N)") { it[1] + "到" }
        sub("(?<![\\dA-Za-z])[-−](?=\\d)") { "负" }
        sub("($N)\\s*%") { "百分之" + number(it[1]) }
        sub("($N)\\s*(?:℃|°C)") { number(it[1]) + "摄氏度" }
        sub("[¥￥]\\s*($N)") { number(it[1]) + "元" }
        sub("(?<![\\d.])2(?=[个位只条张本件次天年块杯名岁周])") { "两" }
        sub(N) { number(it[0]) }
        return t
    }

    private fun digits(s: String) = s.map { DIGITS[it - '0'] }.joinToString("")

    fun number(s: String): String {
        val whole = s.substringBefore('.')
        val fraction = s.substringAfter('.', "")
        // A code or a phone number, not a quantity.
        val head = if (whole.length > 1 && whole[0] == '0' || whole.length > 9) digits(whole) else integer(whole.toLong())
        return if (fraction.isEmpty()) head else head + "点" + digits(fraction)
    }

    private fun integer(n: Long): String {
        if (n == 0L) return "零"
        val out = StringBuilder()
        var gap = false
        for (group in 3 downTo 0) {
            var unit = 1L
            repeat(group * 4) { unit *= 10 }
            val part = (n / unit % 10_000).toInt()
            if (part == 0) {
                gap = out.isNotEmpty()
                continue
            }
            for (place in 3 downTo 0) {
                val digit = part / intArrayOf(1, 10, 100, 1000)[place] % 10
                if (digit == 0) {
                    gap = out.isNotEmpty()
                } else {
                    if (gap) out.append('零')
                    gap = false
                    out.append(DIGITS[digit]).append(SMALL[place])
                }
            }
            out.append(BIG[group])
        }
        return out.toString().let { if (it.startsWith("一十")) it.drop(1) else it }
    }
}
