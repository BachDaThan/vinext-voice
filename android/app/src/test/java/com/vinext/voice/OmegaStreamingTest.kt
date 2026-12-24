package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Speech cache, gear switch and download catalog.
 */
class OmegaStreamingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------- LRU disk

    @Test
    fun cacheRoundTripAndLruEviction() {
        val cache = LruArtifactCache(File(tmp.root, "c"), maxBytes = 300)
        cache.put("a", ByteArray(120) { 1 })
        cache.put("b", ByteArray(120) { 2 })
        assertTrue(cache.get("a") != null) // access bumps recency
        cache.put("c", ByteArray(120) { 3 }) // total 360 > 300 -> evict 'b'
        assertNull("b evicted", cache.get("b"))
        assertTrue(cache.get("a") != null)
        assertTrue(cache.get("c") != null)
        assertTrue(cache.totalBytes() <= 300)
    }

    @Test
    fun cacheIgnoresMissingKeys() {
        val cache = LruArtifactCache(File(tmp.root, "c2"), 1024)
        assertNull(cache.get("nope"))
        assertEquals(0, cache.size())
    }

    @Test
    fun cacheCountsFilesOfEarlierRuns() {
        val dir = File(tmp.root, "c3")
        LruArtifactCache(dir, maxBytes = 300).put("a", ByteArray(200) { 7 })
        File(dir, "crash.part").writeBytes(ByteArray(10))

        val restarted = LruArtifactCache(dir, maxBytes = 300)
        assertEquals(200L, restarted.totalBytes())
        assertEquals(7.toByte(), restarted.get("a")!![0])
        restarted.put("b", ByteArray(200))
        assertNull("the old file is evicted", restarted.get("a"))
        assertEquals("one file on disk", 1, dir.listFiles()!!.size)
    }

    // ------------------------------------------------------ gear switch

    @Test
    fun autoDropsToNanoUnderTwentyPercent() {
        assertEquals(
            BatteryPolicy.Tier.NANO,
            BatteryPolicy.choose(EngineMode.AUTO, batteryPct = 18, powerSave = false),
        )
        assertEquals(
            BatteryPolicy.Tier.NANO,
            BatteryPolicy.choose(EngineMode.AUTO, batteryPct = 50, powerSave = true),
        )
        assertEquals(
            BatteryPolicy.Tier.TURBO,
            BatteryPolicy.choose(EngineMode.AUTO, batteryPct = 80, powerSave = false),
        )
        assertEquals(
            "a weak phone",
            BatteryPolicy.Tier.NANO,
            BatteryPolicy.choose(EngineMode.AUTO, batteryPct = 80, powerSave = false, strong = false),
        )
        assertEquals(
            BatteryPolicy.Tier.TURBO,
            BatteryPolicy.choose(EngineMode.FORCE_TURBO, batteryPct = 80, powerSave = false, strong = false),
        )
    }

    @Test
    fun manualModesAlwaysHonoured() {
        assertEquals(
            BatteryPolicy.Tier.TURBO,
            BatteryPolicy.choose(EngineMode.FORCE_TURBO, batteryPct = 5, powerSave = true),
        )
        assertEquals(
            BatteryPolicy.Tier.NANO,
            BatteryPolicy.choose(EngineMode.FORCE_NANO, batteryPct = 99, powerSave = false),
        )
    }

    @Test
    fun modePrefRoundTrip() {
        assertEquals(EngineMode.AUTO, EngineMode.fromPref(null))
        assertEquals(EngineMode.FORCE_TURBO, EngineMode.fromPref("force_turbo"))
        assertEquals(EngineMode.FORCE_NANO, EngineMode.fromPref("force_nano"))
        assertEquals("force_nano", EngineMode.FORCE_NANO.prefKey)
    }

    // -------------------------------------------------- HF tree fixture

    private val sha = "ab".repeat(32)

    private fun tree(vararg names: String) = names.joinToString(",", "[", "]") {
        """{"type":"file","path":"$it","size":1234,"oid":"x","lfs":{"oid":"$sha","size":1234}}"""
    }

    private val registry = VoiceRegistry.fromJson(TestIo.asset("voices/registry.json").readText())

    @Test
    fun engineSpecTakesExactlyTheRuntimeFiles() {
        for (id in EngineCatalog.ENGINES) {
            val needed = EngineCatalog.files(id, registry.voices)
            val spec = EngineCatalog.engineSpec(id, registry) { repo ->
                val paths = needed.filter { it.repo == repo }.map { it.path } + "README.md"
                EngineCatalog.parseTree(tree(*paths.toTypedArray()))
            }
            assertEquals(needed.map { it.name }, spec.files.map { it.name })
            assertEquals("names are flat and unique", needed.size, needed.map { it.name }.toSet().size)
            assertTrue(spec.files.all { it.sha256 == sha && it.size == 1234L })
            assertEquals("Apache-2.0", spec.license)
        }
        fun urls(id: String) = EngineCatalog.files(id, registry.voices).map { it.url }
        assertTrue(urls("vieneu-nano")[0].endsWith("VieNeu-TTS-v3-Nano/resolve/58743fbdfbc6675cfdbe7b6f6d75489660cb16d9/text_encoder.onnx"))
        assertTrue(urls("vieneu-turbo").any { it.endsWith("/onnx_int8/vieneu_backbone_shared.data") })
        assertTrue(urls("vieneu-turbo").any { "MOSS-Audio-Tokenizer-Nano-ONNX/resolve/" in it })
        assertEquals(54, urls("kokoro").count { it.endsWith(".bin") })
    }

    @Test
    fun engineSpecRefusesAnIncompleteRepo() {
        try {
            EngineCatalog.engineSpec(EngineCatalog.NANO, registry) {
                EngineCatalog.parseTree(tree("config.json"))
            }
            org.junit.Assert.fail("a missing graph must raise")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("text_encoder.onnx"))
        }
    }

    @Test
    fun packSpecsPointAtRealSeedFiles() {
        assertEquals(6, EngineCatalog.PACKS.size)
        for ((packId, url) in EngineCatalog.PACKS) {
            val spec = EngineCatalog.packSpec(packId)
            assertEquals("MIT", spec.license)
            assertEquals(packId, spec.id)
            assertEquals(1, spec.files.size)
            assertEquals(url, spec.files[0].url)
            assertTrue(url.endsWith(".json"))
            assertTrue("raw host", url.startsWith("https://raw.githubusercontent.com/"))
        }
        try {
            EngineCatalog.packSpec("pack_nope")
            org.junit.Assert.fail("unknown pack must raise")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("pack_nope"))
        }
    }

    @Test
    fun formatSizeIsHonest() {
        assertEquals("?", EngineCatalog.formatSize(0))
        assertTrue(EngineCatalog.formatSize(280_000_000).endsWith("MB"))
        assertTrue(EngineCatalog.formatSize(1_500_000_000).endsWith("GB"))
    }
}
