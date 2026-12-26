package com.vinext.voice

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pinned catalogue of the three engines, against the Python twin
 * `voices/model_manifest.json`.
 *
 * This is the test that keeps the two sides of the project agreeing on the
 * numbers a phone will actually verify: a size or hash that drifts here means
 * every download fails closed (`ModelStore` refuses a mismatched file) and the
 * user is told the model is broken. The vocoder hash is real — it is published
 * in the k2-fsa/sherpa-onnx release metadata — and is asserted literally so a
 * typo cannot hide behind a fixture.
 */
class EnginePinsTest {

    private val manifest: JSONObject = JSONObject(TestIo.repoFile("voices/model_manifest.json").readText())

    /** Published in the k2-fsa/sherpa-onnx `vocoder-models` release metadata. */
    private val vocosSha =
        "bcb3b970e384161c4d634f0bb9e999ff1c471b34c9bc0b1049a5014065ed3cc0"

    @Test
    fun theThreeEnginesAndTheirLicenses() {
        assertEquals(listOf("piper-vi", "vizipvoice", "kokoro"), EnginePins.ENGINES.map { it.id })
        assertEquals("MIT", EnginePins.PIPER.license)
        assertEquals("Apache-2.0", EnginePins.VIZIPVOICE.license)
        assertEquals("Apache-2.0", EnginePins.KOKORO.license)
        assertEquals(16_000, EnginePins.PIPER.sampleRate)
        assertEquals(24_000, EnginePins.VIZIPVOICE.sampleRate)
    }

    @Test
    fun everyEnginePassesItsOwnInvariants() {
        for (engine in EnginePins.ENGINES) {
            assertEquals(engine.id, emptyList<String>(), EnginePins.check(engine.id))
        }
    }

    @Test
    fun theVocoderIsPinnedWithItsPublishedHash() {
        val vocoder = EnginePins.VIZIPVOICE.support.single()
        assertEquals("vocos_24khz.onnx", vocoder.name)
        assertEquals(54_157_409L, vocoder.size)
        assertEquals(vocosSha, vocoder.sha256)
        assertEquals("MIT", vocoder.license)
        assertEquals("vocoder", vocoder.role)
        assertTrue(vocoder.url.startsWith("https://github.com/k2-fsa/sherpa-onnx/releases/download/"))
    }

    @Test
    fun theQuantizeTwiceCopiesAreExcluded() {
        val excluded = EnginePins.VIZIPVOICE.excluded
        assertEquals(
            listOf("text_encoder_int8.int8.onnx", "fm_decoder_int8.int8.onnx"),
            excluded,
        )
        val shipped = EnginePins.VIZIPVOICE.files.map { it.path }
        assertTrue(shipped.none { it in excluded })
        assertTrue(shipped.contains("text_encoder.int8.onnx"))
        assertTrue(shipped.contains("fm_decoder.int8.onnx"))
    }

    @Test
    fun theCloneWindowAndVoiceCounts() {
        assertEquals(30, EnginePins.VIZIPVOICE.voiceCount)
        assertEquals(3, EnginePins.VIZIPVOICE.cloneMinSeconds)
        assertEquals(8, EnginePins.VIZIPVOICE.cloneMaxSeconds)
        assertEquals(1, EnginePins.PIPER.voiceCount)
        assertEquals(54, EnginePins.KOKORO.voiceCount)
    }

    @Test
    fun thePinsMatchThePythonManifest() {
        val engines = manifest.getJSONObject("engines")
        for (engine in EnginePins.ENGINES) {
            val python = engines.getJSONObject(engine.id)
            assertEquals(engine.id, python.getString("license"), engine.license)
            assertEquals(engine.id, python.getInt("sample_rate"), engine.sampleRate)
            if (python.has("voice_count")) {
                assertEquals(engine.id, python.getInt("voice_count"), engine.voiceCount)
            }
            val files = python.getJSONArray("files")
            assertEquals(engine.id, files.length(), engine.files.size)
            for (i in 0 until files.length()) {
                val entry = files.getJSONObject(i)
                val pinned = engine.files.single { it.path == entry.getString("path") }
                // The manifest writes JSON null for "not weighed yet"; opt()
                // returns JSONObject.NULL, which is not a Number.
                val pythonSize = if (entry.isNull("size")) null else entry.getLong("size")
                assertEquals("${engine.id}/${pinned.name}", pythonSize, pinned.size)
                val pythonSha = if (entry.isNull("sha256")) null else entry.getString("sha256")
                assertEquals("${engine.id}/${pinned.name}", pythonSha, pinned.sha256)
            }
        }
        val vocoder = engines.getJSONObject("vizipvoice").getJSONArray("support")
            .let { array -> (0 until array.length()).map { array.getJSONObject(it) } }
            .single { it.getString("role") == "vocoder" }

        assertEquals(vocosSha, vocoder.getString("sha256"))
        assertEquals(54_157_409L, vocoder.getLong("size"))
    }

    @Test
    fun unknownSizesAreNullNotGuesses() {
        // `tokens.txt` carries the size the project owner reported, but no
        // hash: the digest supplied for it was 63 hex characters, which is not
        // a SHA-256, so it stays null and the Hub listing covers it.
        val tokens = EnginePins.VIZIPVOICE.files.single { it.name == "tokens.txt" }
        assertEquals(1_600L, tokens.size)
        assertNull(tokens.sha256)
        // A preset directory has neither one size nor one weight to hash.
        val presets = EnginePins.VIZIPVOICE.files.single { it.name == "voices" }
        assertNull(presets.size)
        assertNull(presets.sha256)
        assertEquals("the panel must show '?' rather than a guess", "?",
            EngineCatalog.pinnedSize("vizipvoice"))
        // Piper's sizes are not pinned at all any more: `vivos` is measured by
        // the Hub listing at download time, so there is no total to invent.
        assertNull(EnginePins.totalBytes("piper-vi"))
        assertEquals("?", EngineCatalog.pinnedSize("piper-vi"))
    }

    @Test
    fun onlyTheSequentialAttentionFreeEnginesAreOffered() {
        // The retired pair was slow because it decoded token by token; neither
        // replacement may ever be routed to the old, autoregressive path.
        assertFalse(EnginePins.contains("vizipvoice-turbo"))
        assertFalse(EnginePins.contains("vieneu-nano"))
        assertTrue(EnginePins.contains("vizipvoice"))
        assertTrue(EnginePins.contains("piper-vi"))
    }

    @Test
    fun theAndroidCatalogueUsesTheSameRepositories() {
        val engines = manifest.getJSONObject("engines")
        assertEquals(engines.getJSONObject("vizipvoice").getString("repo"), EnginePins.VIZIPVOICE.repo)
        assertEquals(engines.getJSONObject("piper-vi").getString("repo"), EnginePins.PIPER.repo)
        assertEquals(engines.getJSONObject("kokoro").getString("repo"), EnginePins.KOKORO.repo)
    }
}
