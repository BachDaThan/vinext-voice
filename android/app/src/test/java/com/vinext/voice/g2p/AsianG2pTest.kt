package com.vinext.voice.g2p

import com.vinext.voice.TestIo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Japanese and Chinese against misaki (MeCab + UniDic, jieba + pypinyin). */
class AsianG2pTest {

    private val g2p = IntlG2p { TestIo.asset(it).readBytes() }

    private fun agreement(lang: String): Double {
        val sentences = TestIo.resourceJson("vectors/asian_g2p_vectors.json").getJSONArray(lang)
        var errors = 0
        var total = 0
        for (i in 0 until sentences.length()) {
            val s = sentences.getJSONObject(i)
            val want = s.getString("ipa")
            val got = g2p.forLanguage(lang).convert(s.getString("text"))
            if (System.getenv("G2P_VERBOSE") != null && want != got) println("${s.getString("text")}\n$want\n$got\n")
            errors += editDistance(want, got)
            total += want.length
        }
        return 1 - errors.toDouble() / total
    }

    @Test
    fun japaneseAgreesWithMisaki() = agreement("ja").let { assertTrue("$it", it > 0.99) }

    @Test
    fun chineseAgreesWithMisaki() = agreement("zh").let { assertTrue("$it", it > 0.985) }

    @Test
    fun chineseNumbers() {
        for ((text, spelled) in listOf(
            "2026年12月25日" to "二零二六年十二月二十五日",
            "1995" to "一千九百九十五",
            "10010个" to "一万零一十个",
            "20026" to "二万零二十六",
            "100005000" to "一亿零五千",
            "有3/4的人" to "有四分之三的人",
            "50%" to "百分之五十",
            "-5℃" to "负五摄氏度",
            "3-5个" to "三到五个",
            "3.14" to "三点一四",
            "2个人" to "两个人",
            "10:30" to "十点三十分",
            "¥1,200" to "一千二百元",
            "13800138000" to "一三八零零一三八零零零",
        )) assertEquals(text, spelled, ChineseNumbers.spell(text))
    }

    @Test
    fun japaneseNumbersFollowTheirCounter() {
        for ((text, kana) in listOf(
            "1995年" to "センキューヒャクキュージューゴネン",
            "3本" to "サンボン", "6匹" to "ロッピキ", "10分" to "ジュップン", "8回" to "ハッカイ", "4時" to "ヨジ",
            "2人" to "フタリ", "14人" to "ジューヨニン", "20日" to "ハツカ", "1日" to "イチニチ", "7月" to "シチガツ",
            "3つ" to "ミッツ", "600円" to "ロッピャクエン", "3階" to "サンガイ", "1000万" to "センマン",
            "3.5%" to "サンテンゴパーセント", "三十分" to "サンジュップン", "八千五百" to "ハッセンゴヒャク", "007" to "ゼロゼロナナ",
        )) assertEquals(text, kana, JapaneseNumbers.read(text, 0)!!.second)
        for (text in listOf("一番", "八百屋", "百", "万一", "十分")) assertEquals(text, null, JapaneseNumbers.read(text, 0))
        assertEquals("2026年12月24日", JapaneseNumbers.prepare("2026/12/24"))
    }

    @Test
    fun foreignWordsInsideTheTextAreRead() {
        assertTrue("ˈ" in g2p.forLanguage("ja").convert("新しいiPhoneを買った。"))
        assertTrue("ˈ" in g2p.forLanguage("zh").convert("我喜欢music。"))
    }
}
