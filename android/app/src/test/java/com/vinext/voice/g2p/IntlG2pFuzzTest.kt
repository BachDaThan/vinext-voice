package com.vinext.voice.g2p

import com.vinext.voice.IntlPlan
import com.vinext.voice.SpeechPlan
import com.vinext.voice.TestIo
import com.vinext.voice.asciiDigits
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

/** No text, however odd, may stop the reading of a book. */
class IntlG2pFuzzTest {

    private val pieces = listOf(
        "a", "E", "ss", "Mr. ", "isn't", "'", "-", "--", " ", " ", "\n", ".", ",", ":", "...", "$", "€", "¥", "£", "%", "°C", "/", "~", "1",
        "2", "10", "007", "1,000", "3.14", "99999999999999999999", "12:30", "2026-12-23", "1st", "é", "e\u0301", "ñ", "ß", "œ", "ü", "q", "h", "n'",
        "今日", "は", "ん", "ッ", "ー", "ゃ", "本", "3本", "十", "百万", "年", "个", "〇", "々", "吗", "，", "。", "「", "」", "Ａ", "１", "１２時", "٣", "𝟏𝟐", "𠮷", "😀",
        "\uD83D", "कि", "क्", "ा", "ज़", "१२३", "।", "ऋ", "\u0303", "\u200B", "\u00A0", "đ", "ắ", "Ω", "ж", "한국", "ﬁ", "²", "½", "№", "[", "]", "(", ")", "\\", "\"", "«", "*", "#",
    )

    @Test
    fun neverThrows() {
        val g2p = IntlG2p { TestIo.asset(it).readBytes() }
        val random = Random(5)
        for (lang in listOf("en-US", "en-GB", "ja", "zh", "es", "fr", "it", "pt-BR", "hi")) {
            val reader = g2p.forLanguage(lang)
            repeat(3000) {
                val text = (0..random.nextInt(7)).joinToString("") { pieces[random.nextInt(pieces.size)] }
                try {
                    IntlPlan.of(text).forEach { reader.convert(it.text) }
                    SpeechPlan.of(text)
                } catch (e: RuntimeException) {
                    throw AssertionError("$lang: \"$text\"", e)
                }
            }
        }
    }

    @Test
    fun digitsOfAllScripts() {
        assertEquals("12 時, 123, 3, 12 ² ab", asciiDigits("１２ 時, १२३, ٣, 𝟏𝟐 ² ab"))
        assertEquals("nothing 1", asciiDigits("nothing 1"))
    }
}
