package com.vinext.voice.synth

import com.vinext.voice.TestIo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64
import kotlin.math.sin

/** Pcm and VoiceDsp against Python (scripts/gen_nano_assets.py), plus the voice file. */
class SynthVectorsTest {

    private val vectors = TestIo.resourceJson("vectors/synth_vectors.json")

    private fun signal() = FloatArray(6000) {
        if (it < 1500 || it >= 4300) 0f else (0.5 * sin(it * 0.05) + 0.4 * sin(it * 0.41)).toFloat()
    }

    private fun assertSampled(label: String, want: JSONObject, got: FloatArray) {
        assertEquals(label, want.getInt("length"), got.size)
        val samples = want.getJSONArray("every_37th")
        for (i in 0 until samples.length()) {
            assertEquals("$label [${i * 37}]", samples.getDouble(i), got[i * 37].toDouble(), 2e-5)
        }
    }

    @Test
    fun trimAndFadeMatchesTheSdk() =
        assertSampled("trim", vectors.getJSONObject("trim_and_fade"), Pcm.trimAndFade(signal(), 24_000))

    @Test
    fun voiceColourMatchesVoiceFx() {
        val cases = vectors.getJSONArray("dsp")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val dsp = VoiceDsp.fromSeed(c.getJSONObject("seed"))
            assertSampled("$dsp @${c.getInt("sr")}", c, dsp.colour(signal(), c.getInt("sr")))
        }
    }

    @Test
    fun readsNumPyArchives() {
        val npz = vectors.getJSONObject("npz")
        val file = File.createTempFile("vectors", ".npz")
        file.writeBytes(Base64.getDecoder().decode(npz.getString("base64")))
        val got = NpzReader.read(file).also { file.delete() }
        val want = npz.getJSONObject("arrays")
        assertEquals(want.keySet(), got.keys)
        for (name in want.keySet()) {
            val a = want.getJSONObject(name)
            assertEquals(name, a.getJSONArray("shape").toList(), got[name]!!.shape.toList())
            val data = a.getJSONArray("data")
            assertEquals(name, data.length(), got[name]!!.data.size)
            for (i in 0 until data.length()) {
                assertEquals(name, data.getDouble(i), got[name]!!.data[i].toDouble(), 1e-7)
            }
        }
    }

    @Test
    fun edgeCases() {
        val x = signal()
        assertSame("an identity seed changes nothing", x, VoiceDsp(2.0, 1.1).colour(x, 24_000))
        assertEquals(0, Pcm.trimAndFade(FloatArray(0), 24_000).size)
        assertTrue(Pcm.trimAndFade(FloatArray(5000), 24_000).all { it == 0f })
        assertEquals(6.0, VoiceDsp.fromSeed(JSONObject("""{"pitch_st":99}""")).pitchSemitones, 0.0)
        val pcm = Pcm.toPcm16(floatArrayOf(0f, 1f, -1f, 2f))
        assertEquals(listOf<Byte>(0, 0, -1, 127, 1, -128, -1, 127), pcm.toList())
    }

    @Test
    fun shippedVoicesCoverTheRegistry() {
        val voices = NanoVoices.parse(TestIo.asset("voices/nano_voices.bin").readBytes())
        val registry = TestIo.assetJson("voices/registry.json").getJSONArray("voices")
        val wanted = (0 until registry.length()).map { registry.getJSONObject(it) }
            .filter { it.getString("engine") == "vieneu-nano" }.map { it.getString("voice") }
        assertEquals(11, wanted.size)
        assertEquals(wanted.toSet(), voices.names)
        for (name in wanted) {
            val v = voices[name]!!
            assertEquals(192, v.speaker.size)
            assertEquals(50 * 256, v.style.size)
            assertTrue(v.speaker.any { it != 0f } && v.style.all { it.isFinite() })
        }
    }
}
