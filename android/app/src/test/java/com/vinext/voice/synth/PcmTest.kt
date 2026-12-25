package com.vinext.voice.synth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PcmTest {

    private val rate = 1000 // 10 ms = 10 samples, 40 ms kept = 40, 15 ms fade = 15

    private fun tone(before: Int, loud: Int, after: Int) =
        FloatArray(before + loud + after) { if (it in before until before + loud) 0.5f else 0f }

    @Test
    fun trimsTheEdgesAndKeepsALittleSilence() {
        val out = Pcm.trimAndFade(tone(200, 300, 100), rate)
        assertEquals(40 + 300 + 40, out.size)
        assertEquals(0f, out[39], 0f)
        assertEquals(0.5f, out[40], 0f)
        assertEquals(0.5f, out[339], 0f)
    }

    @Test
    fun fadesWhatStartsLoud() {
        val out = Pcm.trimAndFade(tone(0, 300, 0), rate)
        assertEquals(300, out.size)
        assertEquals(0f, out.first(), 0f)
        assertEquals(0f, out.last(), 0f)
        for (i in 1..14) assertTrue(out[i] > out[i - 1])
        assertEquals(0.5f, out[15], 0f)
    }

    @Test
    fun oddInputs() {
        assertEquals(0, Pcm.trimAndFade(FloatArray(0), rate).size)
        assertTrue(Pcm.trimAndFade(FloatArray(500), rate).all { it == 0f })
        assertEquals(3, Pcm.trimAndFade(FloatArray(3) { 1f }, rate).size)
        assertNull(Pcm.leadingSilence(FloatArray(500), rate))
        assertNull(Pcm.leadingSilence(FloatArray(3) { 1f }, rate))
        assertEquals(0.0, Pcm.trailingSilence(ByteArray(0), rate), 0.0)
    }

    @Test
    fun measuresSilence() {
        assertEquals(160, Pcm.leadingSilence(tone(200, 300, 0), rate))
        assertEquals(0, Pcm.leadingSilence(tone(20, 300, 0), rate))
        assertEquals(0.1, Pcm.trailingSilence(Pcm.toPcm16(tone(200, 300, 100)), rate), 1e-9)
        assertEquals(0.6, Pcm.trailingSilence(Pcm.toPcm16(tone(0, 0, 600)), rate), 1e-9)
    }

    @Test
    fun conversionCanReuseALargerDestination() {
        val wav = tone(2, 3, 1)
        val expected = Pcm.toPcm16(wav)
        val out = ByteArray(expected.size + 4) { 9 }
        Pcm.toPcm16(wav, out)
        assertArrayEquals(expected, out.copyOf(expected.size))
        assertEquals(9, out.last().toInt())
    }

    @Test
    fun clipsInsteadOfWrappingAround() {
        val pcm = Pcm.toPcm16(floatArrayOf(2f, -2f, 0f, -0.25f))
        val back = (0 until 4).map { (pcm[2 * it + 1].toInt() shl 8) or (pcm[2 * it].toInt() and 0xFF) }
        assertEquals(listOf(32767, -32767, 0), back.take(3))
        assertTrue(abs(back[3] + 8192) <= 1)
    }
}
