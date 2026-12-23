package com.vinext.voice

/** Vietnamese number reading, matching sea-g2p's wording ("lẻ", "mốt", "lăm"). */
object ViNumbers {

    private val DIGITS = arrayOf(
        "không", "một", "hai", "ba", "bốn", "năm", "sáu", "bảy", "tám", "chín",
    )

    /** Longer unformatted runs are codes or phone numbers: read digit by digit. */
    private const val MAX_CARDINAL_DIGITS = 9

    /** `1.500.000`, `1.500,75`, `1,500,000`, `2,5`, `3.14`, `42`. */
    const val PATTERN =
        "\\d{1,3}(?:\\.\\d{3})+(?:,\\d+)?|\\d{1,3}(?:,\\d{3}){2,}|\\d+(?:[.,]\\d+)?"

    private val DOT_GROUPED = Regex("\\d{1,3}(?:\\.\\d{3})+(?:,\\d+)?")
    private val COMMA_GROUPED = Regex("\\d{1,3}(?:,\\d{3}){2,}")

    fun digits(run: String): String =
        run.filter { it in '0'..'9' }.map { DIGITS[it - '0'] }.joinToString(" ")

    fun cardinal(n: Long): String {
        require(n >= 0) { "negative: $n" }
        return if (n == 0L) DIGITS[0] else group(n, padded = false).joinToString(" ")
    }

    private fun group(n: Long, padded: Boolean): List<String> {
        val out = ArrayList<String>()
        if (n >= BILLION) {
            out += group(n / BILLION, padded)
            out += "tỷ"
            if (n % BILLION > 0) out += group(n % BILLION, padded = true)
            return out
        }
        var started = padded
        for ((scale, name) in SCALES) {
            val part = ((n / scale) % 1000).toInt()
            if (part == 0) continue
            out += belowThousand(part, started)
            if (name.isNotEmpty()) out += name
            started = true
        }
        return out
    }

    /** [padded]: a higher group was read, so the hundreds place is explicit. */
    private fun belowThousand(n: Int, padded: Boolean): List<String> {
        val out = ArrayList<String>()
        val h = n / 100
        val t = n / 10 % 10
        val u = n % 10
        if (h > 0 || padded) {
            out += DIGITS[h]
            out += "trăm"
            if (t == 0 && u > 0) out += "lẻ"
        }
        when (t) {
            0 -> {}
            1 -> out += "mười"
            else -> {
                out += DIGITS[t]
                out += "mươi"
            }
        }
        if (u > 0) {
            out += when {
                t >= 1 && u == 5 -> "lăm"
                t >= 2 && u == 1 -> "mốt"
                else -> DIGITS[u]
            }
        }
        return out
    }

    private fun integer(run: String): String =
        if (run.length > MAX_CARDINAL_DIGITS || (run.length > 1 && run[0] == '0')) {
            digits(run)
        } else {
            cardinal(run.toLong())
        }

    /** Digits after the separator: trailing zeros are dropped, `75` -> "bảy lăm". */
    private fun fraction(run: String): String {
        val f = run.trimEnd('0').ifEmpty { "0" }
        val words = f.map { DIGITS[it - '0'] }.toMutableList()
        if (f.length >= 2 && f.last() == '5' && f[f.length - 2] != '0') {
            words[words.lastIndex] = "lăm"
        }
        return words.joinToString(" ")
    }

    /** Read one token matched by [PATTERN]. */
    fun read(token: String): String {
        if (COMMA_GROUPED.matches(token)) return grouped(token.replace(",", ""))
        if (DOT_GROUPED.matches(token)) {
            val whole = token.substringBefore(',').replace(".", "")
            val frac = token.substringAfter(',', "")
            return grouped(whole) + if (frac.isEmpty()) "" else " phẩy " + fraction(frac)
        }
        val sep = token.indexOfFirst { it == '.' || it == ',' }
        if (sep < 0) return integer(token)
        val word = if (token[sep] == ',') "phẩy" else "chấm"
        return integer(token.substring(0, sep)) + " $word " + fraction(token.substring(sep + 1))
    }

    private fun grouped(run: String): String =
        if (run.length > 18) digits(run) else cardinal(run.toLong())

    private const val BILLION = 1_000_000_000L
    private val SCALES = listOf(1_000_000L to "triệu", 1_000L to "nghìn", 1L to "")
}
