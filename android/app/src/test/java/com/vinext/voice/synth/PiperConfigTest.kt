package com.vinext.voice.synth

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The Piper sidecar and the phoneme-id contract, without ONNX Runtime.
 *
 * `vi_VN-vivos-x_low.onnx.json` is a real, published file in
 * `rhasspy/piper-voices` (16 kHz x_low voice); its `phoneme_id_map` is the
 * contract the graph was
 * exported against, and the pad symbol between every phone is what
 * `piper_phonemize` produces. Getting that wrong shifts the whole utterance by
 * one frame per phoneme — audible as a lisp, not as an exception — so it is
 * pinned here.
 */
class PiperConfigTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun config(map: String, extra: String = ""): PiperConfig =
        PiperConfig.parse(JSONObject("""{"audio":{"sample_rate":16000},"num_speakers":1,
            "phoneme_id_map":{$map},"phoneme_type":"espeak","num_symbols":4,
            "inference":{"noise_scale":0.667,"length_scale":1.0,"noise_w":0.8}$extra}"""))

    private val simple = "\"_\":[0],\"^\":[1],\"a\":[2],\"b\":[3],\"ɐ\":[4]"

    @Test
    fun theSidecarIsReadAsPublished() {
        val cfg = config(simple)
        assertEquals(16_000, cfg.sampleRate)
        assertEquals(1, cfg.numSpeakers)
        assertEquals("espeak", cfg.phonemeType)
        assertEquals(listOf(2L), cfg.idsFor("a"))
        assertEquals(0.667f, cfg.noiseScale)
        assertEquals(1.0f, cfg.lengthScale)
        assertEquals(0.8f, cfg.noiseW)
    }

    @Test
    fun idsArePaddedAroundAndBetweenPhones() {
        val cfg = config(simple)
        assertEquals(listOf(0L, 2L, 0L, 3L, 0L), cfg.ids("ab")!!.toList())
        // Unknown outcome: nothing but the leading pad is not worth a graph run.
        assertNull(cfg.ids("ΩΩ"))
        assertNull(cfg.ids(""))
    }

    @Test
    fun anUnknownPhoneIsDroppedNotGuessed() {
        val cfg = config(simple)
        assertEquals(cfg.ids("ab")!!.toList(), cfg.ids("aΩb")!!.toList())
    }

    @Test
    fun thePadFallsBackToZeroWhenTheSidecarOmitsIt() {
        val cfg = config("\"a\":[7],\"b\":[8]")
        assertEquals(listOf(0L, 7L, 0L, 8L, 0L), cfg.ids("ab")!!.toList())
    }

    @Test
    fun aSidecarWithoutPhonemesIsAnError() {
        var raised = false
        try {
            PiperConfig.parse(JSONObject("""{"audio":{"sample_rate":22050}}"""))
        } catch (e: IllegalArgumentException) {
            raised = true
        }
        assertTrue("an empty phoneme_id_map must raise", raised)
    }

    @Test
    fun loadReadsTheFileItIsGiven() {
        val file = File(tmp.root, "voice.onnx.json")
        file.writeText("""{"audio":{"sample_rate":16000},"phoneme_id_map":{$simple}}""")
        val cfg = PiperConfig.load(file)
        assertEquals(16_000, cfg.sampleRate)
        assertEquals(listOf(2L), cfg.idsFor("a"))
        // The runtime defaults match the published Vietnamese voice.
        assertEquals(0.667f, cfg.noiseScale)
        assertEquals(0.8f, cfg.noiseW)
    }

    @Test
    fun theEngineRefusesAModelWithoutItsSidecar() {
        val dir = File(tmp.root, "model").also { it.mkdirs() }
        File(dir, OrtPiperSynthesizer.MODEL).writeBytes(ByteArray(16))
        var message: String? = null
        try {
            OrtPiperSynthesizer.load(dir, threads = 1)
        } catch (e: IllegalArgumentException) {
            message = e.message
        }
        assertNotNull("a missing .onnx.json must not be defaulted", message)
        assertTrue(message!!.contains(OrtPiperSynthesizer.CONFIG))
    }

    @Test
    fun theFileNamesAreTheRegistryPaths() {
        assertEquals("vi_VN-vivos-x_low.onnx", OrtPiperSynthesizer.MODEL)
        assertEquals("vi_VN-vivos-x_low.onnx.json", OrtPiperSynthesizer.CONFIG)
        assertEquals(16_000, OrtPiperSynthesizer.SAMPLE_RATE)
    }
}
