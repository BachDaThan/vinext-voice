package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PCM hand-off behavior shared by Nano and Kokoro. */
class SpeechModelTest {

    @Test
    fun chunkedEmissionPreservesEverySample() {
        val input = FloatArray(5_001) { (it % 100 - 50) / 100f }
        val pieces = ArrayList<FloatArray>()

        assertTrue(emitChunked(input, { false }) { pieces += it })

        assertEquals(3, pieces.size)
        assertEquals(2_400, pieces[0].size)
        assertEquals(2_400, pieces[1].size)
        assertEquals(201, pieces[2].size)
        val joined = FloatArray(input.size)
        var offset = 0
        pieces.forEach { piece ->
            piece.copyInto(joined, offset)
            offset += piece.size
        }
        assertTrue(input.contentEquals(joined))
    }

    @Test
    fun chunkedEmissionHonorsCancellationBetweenPieces() {
        val input = FloatArray(4_800) { 0.25f }
        var emitted = 0

        assertFalse(emitChunked(input, { emitted > 0 }) { emitted++ })
        assertEquals(1, emitted)
    }
}
