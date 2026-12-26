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
    fun idleTrimEvictsLeastRecentlyUsedEntries() {
        val cache = LruArtifactCache(File(tmp.root, "trim"), 1024)
        cache.put("old", ByteArray(100) { 1 })
        cache.put("new", ByteArray(100) { 2 })
        assertTrue(cache.get("old") != null) // make new the least recent entry
        cache.trim(100)
        assertNull(cache.get("new"))
        assertTrue(cache.get("old") != null)
        assertEquals(100L, cache.totalBytes())
        cache.trim()
        assertEquals(0, cache.size())
        assertEquals(0L, cache.totalBytes())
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
            BatteryPolicy.Tier.PIPER,
            BatteryPolicy.choose(EngineMode.AUTO, batteryPct = 18, powerSave = false),
        )
        assertEquals(
            BatteryPolicy.Tier.PIPER,
            BatteryPolicy.choose(EngineMode.AUTO, batteryPct = 50, powerSave = true),
        )
        assertEquals(
            BatteryPolicy.Tier.VIZIPVOICE,
            BatteryPolicy.choose(EngineMode.AUTO, batteryPct = 80, powerSave = false),
        )
        assertEquals(
            "a weak phone",
            BatteryPolicy.Tier.PIPER,
            BatteryPolicy.choose(EngineMode.AUTO, batteryPct = 80, powerSave = false, strong = false),
        )
        assertEquals(
            BatteryPolicy.Tier.VIZIPVOICE,
            BatteryPolicy.choose(EngineMode.FORCE_VIZIPVOICE, batteryPct = 80, powerSave = false, strong = false),
        )
    }

    @Test
    fun manualModesAlwaysHonoured() {
        assertEquals(
            BatteryPolicy.Tier.VIZIPVOICE,
            BatteryPolicy.choose(EngineMode.FORCE_VIZIPVOICE, batteryPct = 5, powerSave = true),
        )
        assertEquals(
            BatteryPolicy.Tier.PIPER,
            BatteryPolicy.choose(EngineMode.FORCE_PIPER, batteryPct = 99, powerSave = false),
        )
    }

    @Test
    fun modePrefRoundTrip() {
        assertEquals(EngineMode.AUTO, EngineMode.fromPref(null))
        assertEquals(EngineMode.FORCE_VIZIPVOICE, EngineMode.fromPref("force_vizipvoice"))
        assertEquals(EngineMode.FORCE_PIPER, EngineMode.fromPref("force_piper"))
        assertEquals(EngineMode.BATTERY_SAVER, EngineMode.fromPref("battery_saver"))
        assertEquals("force_piper", EngineMode.FORCE_PIPER.prefKey)
        assertEquals("battery_saver", EngineMode.BATTERY_SAVER.prefKey)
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
            // A pinned hash wins; everything else comes from the tree listing,
            // and the vocoder keeps the hash published with its release.
            val pinned = EnginePins.of(id).files.mapNotNull { it.sha256 } +
                EnginePins.of(id).support.mapNotNull { it.sha256 }
            for (file in spec.files) {
                if (file.sha256 in pinned) continue
                assertEquals(file.name, sha, file.sha256)
                assertEquals(file.name, 1234L, file.size)
            }
            assertEquals(EnginePins.of(id).license, spec.license)
        }
        val licenses = EngineCatalog.ENGINES.associateWith { EnginePins.of(it).license }
        assertEquals(mapOf("piper-vi" to "MIT", "vizipvoice" to "Apache-2.0", "kokoro" to "Apache-2.0"),
            licenses)
        fun urls(id: String) = EngineCatalog.files(id, registry.voices).map { it.url }
        assertEquals(
            "https://huggingface.co/rhasspy/piper-voices/resolve/main/" +
                "vi/vi_VN/vais1000/medium/vi_VN-vais1000-medium.onnx",
            urls("piper-vi")[0],
        )
        assertTrue(urls("vizipvoice").any { it.endsWith("/text_encoder.int8.onnx") })
        assertTrue(urls("vizipvoice").any { it.endsWith("/fm_decoder.int8.onnx") })
        // The quantize-twice duplicates must never be downloaded.
        assertTrue(urls("vizipvoice").none { it.contains("text_encoder_int8.int8.onnx") })
        assertTrue(urls("vizipvoice").none { it.contains("fm_decoder_int8.int8.onnx") })
        // The flow matcher emits log-mel, so the Vocos vocoder is mandatory.
        val vocoder = urls("vizipvoice").single { it.endsWith("vocos_24khz.onnx") }
        assertTrue(vocoder, vocoder.startsWith("https://github.com/k2-fsa/sherpa-onnx/releases/download/"))
        assertEquals(54, urls("kokoro").count { it.endsWith(".bin") })
    }

    @Test
    fun engineSpecRefusesAnIncompleteRepo() {
        try {
            EngineCatalog.engineSpec(EngineCatalog.PIPER, registry) {
                EngineCatalog.parseTree(tree("config.json"))
            }
            org.junit.Assert.fail("a missing graph must raise")
        } catch (e: java.io.IOException) {
            assertTrue(e.message, e.message!!.contains("vi_VN-vais1000-medium.onnx"))
        }
    }

    @Test
    fun packSpecsPointAtRealSeedFiles() {
        assertEquals(14, registry.packs.size)
        assertEquals(1000, registry.packs.sumOf { it.count })
        for (pack in registry.packs) {
            val spec = EngineCatalog.packSpec(pack)
            assertEquals("MIT", spec.license)
            assertEquals(pack.id, spec.id)
            assertEquals("${pack.id}.json", spec.files.single().name)
            val path = spec.files.single().url.removePrefix(EngineCatalog.RAW_BASE + "/")
            val file = org.json.JSONObject(TestIo.repoFile(path).readText())
            assertEquals(pack.id, file.getString("id"))
            assertEquals(pack.count, file.getJSONArray("voices").length())
        }
    }

    @Test
    fun formatSizeIsHonest() {
        assertEquals("?", EngineCatalog.formatSize(0))
        assertTrue(EngineCatalog.formatSize(280_000_000).endsWith("MB"))
        assertTrue(EngineCatalog.formatSize(1_500_000_000).endsWith("GB"))
    }
}
