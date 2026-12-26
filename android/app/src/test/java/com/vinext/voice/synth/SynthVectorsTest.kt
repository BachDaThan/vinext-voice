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

/** Pcm and VoiceDsp against the Python reference (scripts/voice_fx.py vectors). */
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
    fun theVietnameseVoicesMatchTheNewEngines() {
        // Piper-Vi is a single speaker, declared once in `engines` (its
        // default_voice and the file the package ships) rather than repeated
        // as a row of `voices`.
        val root = TestIo.assetJson("voices/registry.json")
        val registry = root.getJSONArray("voices")
        val piper = root.getJSONObject("engines").getJSONObject("piper-vi")
        assertEquals("vais1000", piper.getString("default_voice"))
        assertTrue(piper.getString("model_path"),
            piper.getString("model_path").endsWith("vi_VN-vais1000-medium.onnx"))
        assertEquals("no piper-vi row in voices", 0,
            (0 until registry.length()).map { registry.getJSONObject(it) }
                .count { it.getString("engine") == "piper-vi" })

        // The 33 clone-capable voices share the model's 30 prompts, and every
        // one of them declares a valid preset index.
        val zip = (0 until registry.length()).map { registry.getJSONObject(it) }
            .filter { it.getString("engine") == "vizipvoice" }
        assertEquals(33, zip.size)
        for (voice in zip) {
            assertTrue("preset_index of ${voice.getString("id")}", voice.has("preset_index"))
            val index = voice.getInt("preset_index")
            assertTrue("$index in 0..29", index in 0..29)
            assertTrue(voice.getBoolean("clone"))
            assertEquals("piper-vi", voice.getString("fast_engine"))
        }
        assertEquals(30, zip.map { it.getInt("preset_index") }.toSet().size)
    }
}
