package com.vinext.voice

import com.vinext.voice.SpeechPlan.Gap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechPlanTest {

    private val chapter = """
        Chương 105: Đại chiến
        Hắn nhìn về phía chân trời xa xăm, nơi những đám mây đen đang cuồn cuộn kéo đến, trong lòng dâng lên một cảm giác bất an khó tả. "Ngươi là ai?" Lão giả hỏi.
        Không ai trả lời. Gió thổi qua, lá rụng đầy sân; 3000 đệ tử đứng im lặng như tờ.
    """.trimIndent()

    @Test
    fun chunksFitTheModelAndLoseNothing() {
        val plan = SpeechPlan.of(chapter)
        assertTrue(plan.size >= 3)
        assertTrue(plan.all { it.text.length in 1..SpeechPlan.MAX_CHARS + 20 })
        val all = plan.joinToString(" ") { it.text }
        for (word in listOf("một trăm lẻ năm", "chân trời", "bất an", "lão giả", "ba nghìn", "như tờ")) {
            assertTrue("$word missing in $all", word in all)
        }
    }

    @Test
    fun paragraphsPauseLongestAndTheLastChunkDoesNot() {
        val plan = SpeechPlan.of(
            "Đây là đoạn văn thứ nhất của truyện.\nĐây là đoạn văn thứ hai của truyện.",
        )
        assertEquals(listOf(Gap.PARAGRAPH, Gap.NONE), plan.map { it.gapAfter })
    }

    @Test
    fun aLongOpeningIsCutAtPunctuationForAFastStart() {
        val first = SpeechPlan.of(
            "Sáng sớm hôm ấy trời mưa rất to, cả làng không một ai dám bước chân ra khỏi nhà vì sợ lũ về.",
        ).first()
        assertEquals("sáng sớm hôm ấy trời mưa rất to,", first.text)
        assertEquals(Gap.MINOR, first.gapAfter)
    }

    @Test
    fun nothingSpeakableGivesNoChunks() {
        for (t in listOf("", "   ", "***", "\n\n", "😂😂", "...!!!")) {
            assertEquals(t, emptyList<SpeechPlan.Chunk>(), SpeechPlan.of(t))
        }
    }
}
