package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Speech cache, gear switch and download catalog.
 */
class OmegaStreamingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A deadlock fails this test in 90 s and prints the stuck thread. */
    @get:Rule
    val hang = Timeout.builder()
        .withTimeout(90, TimeUnit.SECONDS)
        .withLookingForStuckThread(true)
        .build()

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
        // The fake Hub listing knows every pinned file, two preset prompts and
        // a README — the README must never be downloaded.
        val presets = listOf("voices/adam.wav", "voices/adam.txt")
        for (id in EngineCatalog.ENGINES) {
            val needed = EngineCatalog.files(id, registry.voices)
            val spec = EngineCatalog.engineSpec(id, registry) { repo ->
                val paths = needed.filter { it.repo == repo }.map { it.path } + presets + "README.md"
                EngineCatalog.parseTree(tree(*paths.toTypedArray()))
            }
            assertTrue("names are flat and unique",
                spec.files.size == spec.files.map { it.name }.toSet().size)
            assertTrue("nothing unmentioned sneaks in",
                spec.files.none { it.name == "README.md" })
            // A directory pin is expanded: its own name is not a download.
            val pins = EnginePins.of(id).files.map { it.name }
            assertTrue(spec.files.all { it.url.startsWith("https://") })
            assertTrue("pinned hash wins",
                spec.files.filter { it.sha256 == sha }.size >= EnginePins.of(id).files.count {
                    it.sha256 == null && '.' in it.name
                })
            if (id == "vizipvoice") {
                assertTrue("preset prompts are fetched", spec.files.any { it.name == "adam.wav" })
                assertFalse("the directory pin is not a file",
                    spec.files.any { it.name in pins.filter { p -> '.' !in p } })
            }
        }
        val licenses = EngineCatalog.ENGINES.associateWith { EnginePins.of(it).license }
        assertEquals(mapOf("piper-vi" to "MIT", "vizipvoice" to "Apache-2.0", "kokoro" to "Apache-2.0"),
            licenses)
        // A pinned file carries no explicit url: the Hub one is derived.
        fun urls(id: String) = EngineCatalog.files(id, registry.voices).map { it.downloadUrl }
        assertEquals(
            "https://huggingface.co/rhasspy/piper-voices/resolve/main/" +
                "vi/vi_VN/vivos/x_low/vi_VN-vivos-x_low.onnx",
            urls("piper-vi")[0],
        )
        assertTrue(urls("vizipvoice").any { it.endsWith("/text_encoder.int8.onnx") })
        assertTrue(urls("vizipvoice").any { it.endsWith("/fm_decoder.int8.onnx") })
        // The quantize-twice duplicates must never be downloaded.
        assertTrue(urls("vizipvoice").none { it.contains("text_encoder_int8.int8.onnx") })
        assertTrue(urls("vizipvoice").none { it.contains("fm_decoder_int8.int8.onnx") })
        // The flow matcher emits log-mel, so the Vocos vocoder is mandatory.
        // This fake listing has no vocoder of the repo's own, so the pinned
        // release asset is the fallback that must be used.
        val vocoder = urls("vizipvoice").single { it.endsWith("vocos_24khz.onnx") }
        assertTrue("the vocoder falls back to the sherpa-onnx release",
            vocoder.startsWith("https://github.com/k2-fsa/sherpa-onnx/releases/download/"))
        assertEquals(54, urls("kokoro").count { it.endsWith(".bin") })
    }

    @Test
    fun theVocoderIsTakenFromTheModelRepoWhenItShipsOne() {
        // A repo that publishes its own vocoder must not cost a second host.
        val spec = EngineCatalog.engineSpec(EngineCatalog.VIZIPVOICE, registry) { repo ->
            val needed = EngineCatalog.files(EngineCatalog.VIZIPVOICE, registry.voices)
                .filter { it.repo == repo }.map { it.path } + listOf("voices/adam.wav", "voices/adam.txt")
            val own = if (repo.id.contains("ViZipVoice")) listOf("vocoder/vocos_24khz.onnx") else emptyList()
            EngineCatalog.parseTree(tree(*(needed + own).toTypedArray()))
        }
        val vocoder = spec.files.single { it.name.endsWith("vocos_24khz.onnx") }
        assertEquals(
            "https://huggingface.co/BachDaThan/ViZipVoice-ONNX-INT8/resolve/main/vocoder/vocos_24khz.onnx",
            vocoder.url,
        )
        // Hash and size come from the same listing, so the file is verified
        // even though it was not pinned in EnginePins.
        assertEquals(sha, vocoder.sha256)
        assertEquals(1234L, vocoder.size)
        // Exactly one vocoder: the pinned release asset is not also fetched.
        assertEquals(1, spec.files.count { it.name.contains("vocos") })
    }

    @Test
    fun engineSpecRefusesAnIncompleteRepo() {
        try {
            EngineCatalog.engineSpec(EngineCatalog.PIPER, registry) {
                EngineCatalog.parseTree(tree("config.json"))
            }
            org.junit.Assert.fail("a missing graph must raise")
        } catch (e: java.io.IOException) {
            assertTrue(e.message, e.message!!.contains("vi_VN-vivos-x_low.onnx"))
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
