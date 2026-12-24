package com.vinext.voice.g2p

import java.text.Normalizer

/**
 * Japanese to Kokoro phonemes, following misaki's cutlet.py (MIT).
 *
 * Words and readings come from the Sudachi dictionary (Apache-2.0): the split
 * with the lowest word and connection cost wins. [costs] is the 256 x 256
 * connection table made by scripts/japanese_words.py.
 */
class JapaneseG2p(
    private val dictionary: SortedLines,
    private val costs: ShortArray,
    private val latin: (String) -> String,
) : G2p {

    private class Node(val cost: Int, val right: Int, val before: Node?, val text: String, val sound: String)

    private val unknown = dictionary["?"]!!.toInt()

    override fun convert(text: String): String {
        val t = JapaneseNumbers.prepare(Normalizer.normalize(text, Normalizer.Form.NFKC)).replace("...", "…")
        val out = StringBuilder()
        var at = 0
        while (at < t.length) {
            val number = JapaneseNumbers.read(t, at)
            if (number != null) {
                out.append(ipa(number.second)).append(' ')
                at = number.first
                continue
            }
            val run = RUN.find(t, at)!!
            var end = run.range.last + 1
            when {
                run.groupValues[1].isNotEmpty() -> {
                    // A number written in kanji ends the run.
                    end = (at + 1 until end).firstOrNull { JapaneseNumbers.startsAt(t, it) } ?: end
                    for (word in words(t.substring(at, end))) out.append(ipa(word)).append(' ')
                }
                run.groupValues[2].isNotEmpty() -> out.append(latin(run.value)).append(' ')
                run.value in OPENING -> out.append(' ').append(OPENING[run.value])
                else -> {
                    val mark = MARKS[run.value] ?: run.value
                    if (mark in ".,?!:;”»…") while (out.isNotEmpty() && out.last() == ' ') out.setLength(out.length - 1)
                    out.append(mark).append(' ')
                }
            }
            at = end
        }
        return out.toString().replace(SPACES, " ").replace(BEFORE_STOP, "").replace(AFTER_STOP, "").trim()
    }

    /** The katakana of every spoken word in a run of kanji and kana. */
    private fun words(text: String): List<String> {
        val ends = arrayOfNulls<ArrayList<Node>>(text.length + 1)
        ends[0] = arrayListOf(Node(0, 0, null, "", ""))
        fun add(from: List<Node>, end: Int, left: Int, right: Int, cost: Int, word: String, sound: String) {
            val before = from.minByOrNull { it.cost + costs[it.right * CLASSES + left] }!!
            val total = before.cost + costs[before.right * CLASSES + left] + cost
            (ends[end] ?: ArrayList<Node>().also { ends[end] = it }) += Node(total, right, before, word, sound)
        }
        for (i in text.indices) {
            val from = ends[i] ?: continue
            var found = false
            for (j in i + 1..minOf(text.length, i + MAX_WORD)) {
                val word = text.substring(i, j)
                val line = dictionary[word]?.removePrefix("*") ?: continue
                if (line.isEmpty()) continue
                found = true
                for (option in line.split(' ')) {
                    val f = option.split(',')
                    add(from, j, f[0].toInt(), f[1].toInt(), f[2].toInt() * STEP, word, f.getOrNull(3) ?: katakana(word))
                }
            }
            // Names and loanwords the dictionary does not know.
            if (text[i] in KATAKANA && (i == 0 || text[i - 1] !in KATAKANA)) {
                val j = (i until text.length).firstOrNull { text[it] !in KATAKANA } ?: text.length
                add(from, j, unknown, unknown, 9_000 + 500 * (j - i), text.substring(i, j), text.substring(i, j))
                found = true
            }
            if (!found) {
                val c = text.substring(i, i + 1)
                add(from, i + 1, unknown, unknown, 15_000, c, if (c[0] in '㐀'..'鿿' || c == "々") "" else katakana(c))
            }
        }
        val path = generateSequence(ends[text.length]!!.minByOrNull { it.cost + costs[it.right * CLASSES] }) { it.before }
            .takeWhile { it.before != null }.toList().asReversed()

        // Words that belong together are spoken without a space.
        val out = ArrayList<String>()
        var i = 0
        while (i < path.size) {
            var end = i + 1
            val joined = StringBuilder(path[i].text)
            for (j in i + 1 until path.size) {
                joined.append(path[j].text)
                if (joined.length > MAX_JOIN) break
                if (dictionary[joined.toString()]?.startsWith("*") == true) end = j + 1
            }
            out += path.subList(i, end).joinToString("") { it.sound }
            i = end
        }
        return out
    }

    internal companion object {
        const val CLASSES = 256
        private const val STEP = 50
        private const val MAX_WORD = 16
        private const val MAX_JOIN = 24
        private const val SMALL = "ャュョァィゥェォ"
        private val KATAKANA = 'ァ'..'ー'
        private val RUN = Regex("([ぁ-ゖァ-ヺー々〆一-鿿㐀-䶿]+)|([A-Za-z][A-Za-z' -]*)|[\\s\\S]")
        private val SPACES = Regex("\\s+")
        private val BEFORE_STOP = Regex("(?<![!\",.:;?»—…”]) (?=ʔ)")
        private val AFTER_STOP = Regex("(?<=ʔ) (?![\"«“])")
        private val OPENING = mapOf("「" to "“", "『" to "“", "«" to "“", "“" to "“", "(" to "«", "《" to "«", "【" to "«", "[" to "«")
        private val MARKS = mapOf(
            "。" to ".", "、" to ",", "」" to "”", "』" to "”", "»" to "”", ")" to "»", "》" to "»", "】" to "»", "]" to "»",
            "・" to " ", "~" to "—", "〜" to "—", "-" to "—",
        )

        private val TABLE: Map<String, String> = (
            "ァa アa ィi イi ゥɯ ウɯ ェe エe ォo オo カka ガɡa キkʲi ギɡʲi クkɯ グɡɯ ケke ゲɡe コko ゴɡo サsa ザʣa シɕi ジʥi " +
            "スsɨ ズzɨ セse ゼʣe ソso ゾʣo タta ダda チʨi ヂʥi ツʦɨ ヅzɨ テte デde トto ドdo ナna ニɲi ヌnɯ ネne ノno ハha " +
            "バba パpa ヒçi ビbʲi ピpʲi フɸɯ ブbɯ プpɯ ヘhe ベbe ペpe ホho ボbo ポpo マma ミmʲi ムmɯ メme モmo ャja ヤja " +
            "ュjɯ ユjɯ ョjo ヨjo ラɾa リɾʲi ルɾɯ レɾe ロɾo ヮβa ワβa ヰi ヱe ヲo ヴvɯ ヵka ヶke ヷva ヸvʲi ヹve ヺvo イェje " +
            "ウィβi ウェβe ウォβo キェkʲe キャkʲa キュkʲɨ キョkʲo ギャɡʲa ギュɡʲɨ ギョɡʲo クァkᵝa クィkᵝi クェkᵝe クォkᵝo グァɡᵝa " +
            "グィɡᵝi グェɡᵝe グォɡᵝo シェɕe シャɕa シュɕɨ ショɕo ジェʥe ジャʥa ジュʥɨ ジョʥo チェʨe チャʨa チュʨɨ チョʨo ヂャʥa ヂュʥɨ " +
            "ヂョʥo ツァʦa ツィʦʲi ツェʦe ツォʦo ティtʲi テュtʲɨ ディdʲi デュdʲɨ トゥtɯ ドゥdɯ ニェɲe ニャɲa ニュɲɨ ニョɲo ヒェçe " +
            "ヒャça ヒュçɨ ヒョço ビャbʲa ビュbʲɨ ビョbʲo ピャpʲa ピュpʲɨ ピョpʲo ファɸa フィɸʲi フェɸe フォɸo フュɸʲɨ フョɸʲo " +
            "ミャmʲa ミュmʲɨ ミョmʲo リャɾʲa リュɾʲɨ リョɾʲo ヴァva ヴィvʲi ヴェve ヴォvo ヴュbʲɨ ヴョbʲo "
            ).split(' ').filter { it.isNotEmpty() }.associate { pair ->
            val kana = pair.takeWhile { it in 'ァ'..'ヺ' }
            kana to pair.substring(kana.length)
        }

        fun katakana(s: String) = s.map { if (it in 'ぁ'..'ゖ') it + 96 else it }.joinToString("")

        fun ipa(kana: String): String {
            val out = StringBuilder()
            var i = 0
            while (i < kana.length) {
                val pair = if (i + 1 < kana.length) TABLE[kana.substring(i, i + 2)] else null
                val c = kana[i]
                when {
                    pair != null -> {
                        out.append(pair)
                        i++
                    }
                    c == 'ー' -> out.append('ː')
                    c == 'ッ' -> out.append('ʔ')
                    c == 'ン' -> out.append(nasal(TABLE[kana.drop(i + 1).take(1)].orEmpty()))
                    i + 1 < kana.length && kana[i + 1] in SMALL && c !in SMALL -> {
                        out.append(TABLE[c.toString()].orEmpty().dropLast(1)).append(TABLE[kana[i + 1].toString()])
                        i++
                    }
                    else -> out.append(TABLE[c.toString()].orEmpty())
                }
                i++
            }
            return out.toString()
        }

        private fun nasal(next: String) = when (next.firstOrNull()) {
            null -> 'ɴ'
            in "mpb" -> 'm'
            in "kɡ" -> 'ŋ'
            in "ɲʨʥ" -> 'ɲ'
            in "ntdɾz" -> 'n'
            else -> 'ɴ'
        }
    }
}
