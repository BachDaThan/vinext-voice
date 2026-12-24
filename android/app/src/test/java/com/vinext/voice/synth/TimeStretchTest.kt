package com.vinext.voice.synth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class TimeStretchTest {

    private val rate = 48_000
    private val tone = FloatArray(rate) { (0.5 * sin(2 * PI * 200 * it / rate)).toFloat() }

    private fun stretch(tempo: Double, pieces: Int): FloatArray {
        val s = TimeStretch(tempo, rate)
        var out = FloatArray(0)
        for (piece in tone.toList().chunked(tone.size / pieces)) out += s.push(piece.toFloatArray())
        return out + s.finish()
    }

    @Test
    fun changesTheLengthButNotThePitch() {
        for (tempo in listOf(0.5, 0.8, 1.3, 2.0, 3.0)) {
            val out = stretch(tempo, 1)
            // It may run ahead by less than a hop (22 ms).
            assertEquals("$tempo", tone.size / tempo, out.size.toDouble(), 1080.0)
            val body = out.copyOfRange(out.size / 10, out.size * 8 / 10)
            val crossings = (1 until body.size).count { body[it - 1] < 0 && body[it] >= 0 }
            assertEquals("$tempo", 200.0, crossings * rate.toDouble() / body.size, 8.0)
            // No clicks: a 200 Hz tone moves at most 0.013 per sample.
            assertTrue("$tempo", (1 until body.size).all { abs(body[it] - body[it - 1]) < 0.05 })
        }
    }

    @Test
    fun theSizeOfThePiecesDoesNotMatter() {
        assertArrayEquals(stretch(1.4, 1), stretch(1.4, 7), 1e-6f)
    }

    @Test
    fun tempoOneChangesNothing() {
        assertArrayEquals(tone, stretch(1.0, 5), 0f)
    }

    @Test
    fun aTinyClipKeepsItsLength() {
        val s = TimeStretch(2.0, rate)
        assertEquals(50, s.push(FloatArray(100) { 0.1f }).size + s.finish().size)
    }
}
