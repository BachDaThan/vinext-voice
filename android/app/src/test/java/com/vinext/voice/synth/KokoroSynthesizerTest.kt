package com.vinext.voice.synth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KokoroSynthesizerTest {

    private val runs = ArrayList<Triple<List<Long>, Float, Float>>()
    private val model = KokoroSynthesizer(
        vocab = mapOf("a" to 5L, "b" to 6L, " " to 7L),
        graph = { ids, style, speed ->
            runs += Triple(ids.toList(), style[0], speed)
            FloatArray(24_000) { if (it in 6000..18000) 2f else 0f }
        },
    ) { voice, n ->
        assertEquals("af_heart", voice)
        FloatArray(256) { n.toFloat() }
    }

    @Test
    fun framesTheIdsAndPicksTheStyleOfThatLength() {
        val wav = model.synthesize("ab?a", "af_heart", 1.5)
        assertEquals(listOf(Triple(listOf(0L, 5L, 6L, 5L, 0L), 3f, 1.5f)), runs)
        assertTrue("silence is cut", wav.size in 12_000..18_000)
        assertTrue("clipped", wav.all { it in -1f..1f })
    }

    @Test
    fun splitsWhatIsTooLong() {
        model.synthesize("a".repeat(600), "af_heart", trim = false)
        assertEquals(listOf(512, 92), runs.map { it.first.size })
    }

    @Test
    fun nothingToSay() {
        assertEquals(0, model.synthesize("??", "af_heart").size)
        assertTrue(runs.isEmpty())
    }
}
