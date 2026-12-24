package com.vinext.voice.g2p

import com.vinext.voice.Router
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The pronunciation of every Kokoro language, without native code or GPL parts.
 * [asset] reads a file of the APK's assets; dictionaries load on first use.
 */
class IntlG2p(private val asset: (String) -> ByteArray) {

    private val loaded = HashMap<String, G2p>()

    @Synchronized
    fun forLanguage(lang: String): G2p {
        val key = Router.fold(lang).let { if (it == "en-gb") it else it.substringBefore('-') }
        return loaded.getOrPut(key) {
            when (key) {
                "en-gb" -> english("gb", british = true)
                "en" -> english("us", british = false)
                "zh" -> ChineseG2p(lines("zh")) { forLanguage("en").convert(it) }
                "ja" -> JapaneseG2p(lines("ja"), costs()) { forLanguage("en").convert(it) }
                "es" -> SpanishG2p()
                "fr" -> FrenchG2p()
                "hi" -> HindiG2p()
                "it" -> ItalianG2p()
                "pt" -> PortugueseG2p()
                else -> throw IllegalArgumentException("no pronunciation for $lang")
            }
        }
    }

    private fun lines(name: String) = SortedLines(asset("g2p/$name.dict"))

    private fun costs(): ShortArray {
        val values = ByteBuffer.wrap(asset("g2p/ja_costs.bin")).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(values.remaining()).also { values.get(it) }
    }

    private fun english(accent: String, british: Boolean) =
        EnglishG2p(british, lines("en_$accent"), LetterToSound(lines("en_${accent}_letters")))
}
