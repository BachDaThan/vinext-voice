package com.vinext.voice.g2p

/** Digits to English words. */
internal object EnglishNumbers {

    private val ONES = (
        "zero one two three four five six seven eight nine ten eleven twelve thirteen " +
            "fourteen fifteen sixteen seventeen eighteen nineteen"
        ).split(' ')
    private val TENS = "x x twenty thirty forty fifty sixty seventy eighty ninety".split(' ')
    private val SCALES = listOf("", " thousand", " million", " billion", " trillion", " quadrillion")
    private val ORDINALS = mapOf(
        "one" to "first", "two" to "second", "three" to "third", "five" to "fifth",
        "eight" to "eighth", "nine" to "ninth", "twelve" to "twelfth",
    )

    /** Any length: more digits than a quadrillion are read one by one. */
    fun cardinal(digits: String): String {
        val number = digits.trimStart('0')
        if (number.isEmpty()) return "zero"
        if (number.length > 18) return spell(digits)
        val groups = number.reversed().chunked(3).map { it.reversed().toInt() }
        return groups.indices.reversed().filter { groups[it] > 0 }
            .joinToString(" ") { hundreds(groups[it]) + SCALES[it] }
    }

    private fun hundreds(n: Int): String {
        val rest = n % 100
        val low = when {
            rest == 0 -> ""
            rest < 20 -> ONES[rest]
            rest % 10 == 0 -> TENS[rest / 10]
            else -> "${TENS[rest / 10]} ${ONES[rest % 10]}"
        }
        return listOf(if (n >= 100) "${ONES[n / 100]} hundred" else "", low)
            .filter { it.isNotEmpty() }.joinToString(" ")
    }

    fun spell(digits: String): String = digits.map { ONES[it - '0'] }.joinToString(" ")

    fun ordinal(digits: String): String {
        val words = cardinal(digits)
        val head = words.substringBeforeLast(' ', "")
        val last = words.substringAfterLast(' ')
        val end = ORDINALS[last] ?: if (last.endsWith("y")) last.dropLast(1) + "ieth" else last + "th"
        return if (head.isEmpty()) end else "$head $end"
    }

    /** Four digits without a comma: "nineteen ninety five", "two thousand five". */
    fun year(digits: String): String {
        val century = digits.substring(0, 2)
        val rest = digits.substring(2)
        return when {
            digits[0] == '0' || digits.substring(1, 3) == "00" -> cardinal(digits)
            rest == "00" -> cardinal(century) + " hundred"
            rest[0] == '0' -> "${cardinal(century)} oh ${cardinal(rest)}"
            else -> "${cardinal(century)} ${cardinal(rest)}"
        }
    }
}
