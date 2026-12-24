package com.vinext.voice

import com.vinext.voice.SpeechPlan.Gap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IntlPlanTest {

    private fun texts(s: String) = IntlPlan.of(s).map { it.text }

    @Test
    fun startsWithAShortChunkAndPacksTheRest() {
        val s = "This is a sentence of about fifty letters in all, yes."
        val plan = texts(List(5) { s }.joinToString(" "))
        assertEquals(listOf(s, "$s $s $s", s), plan)
    }

    @Test
    fun abbreviationsAndNumbersStayWhole() {
        assertEquals(listOf("It costs 3.14 at example.com today."), texts("It costs 3.14 at example.com today."))
    }

    @Test
    fun cjkEndsNeedNoSpace() {
        val s = "今日は東京へ行きました。"
        assertEquals(listOf(s + s, s + s + s), texts(s.repeat(5)))
    }

    @Test
    fun paragraphsGetTheLongestPause() {
        val plan = IntlPlan.of("Chapter one\n\nHe left. \"Why?\"")
        assertEquals(listOf("Chapter one", "He left. \"Why?\""), plan.map { it.text })
        assertEquals(listOf(Gap.PARAGRAPH, Gap.NONE), plan.map { it.gapAfter })
    }

    @Test
    fun nothingIsLostOrTooLong() {
        val word = "word, ".repeat(100) + "end."
        val wide = "字".repeat(300)
        for (s in listOf(word, wide)) {
            val plan = texts(s)
            assertEquals(s.filter { it != ' ' }, plan.joinToString("").filter { it != ' ' })
            assertTrue(plan.all { it.length <= 200 })
        }
        assertTrue(texts(" ... \n --- ").isEmpty())
    }
}
