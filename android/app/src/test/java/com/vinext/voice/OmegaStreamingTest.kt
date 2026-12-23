package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Omega streaming/mode/buffer/cache/segmentation/pronunciation vectors —
 * the pure-logic half of the Omega upgrade, all JVM-testable.
 */
class OmegaStreamingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // -------------------------------------------------- first-chunk fast

    @Test
    fun planCutsFirstChunkToSixtyChars() {
        val text = Chunker.normalize(
            "Có một chuyện lạ ở Tokyo ngày đó, mọi người đều chạy " +
                "ra đường để xem chuyện gì đang xảy ra với thành phố.",
        )
        val cache = LruArtifactCache(File(tmp.root, "cache"), 1024 * 1024)
        val coordinator = StreamingCoordinator(
            render = { t -> t.toByteArray() },
            cache = cache,
            executor = java.util.concurrent.Executors.newSingleThreadExecutor(),
        )
        val plan = coordinator.plan(text)
        assertTrue(plan.isNotEmpty())
        assertTrue(
            "first chunk ${plan[0].length} > 60",
            plan[0].length <= 60,
        )
        // nothing lost: first + remainder rejoin the normalized text
        assertEquals(text, plan.joinToString(" "))
    }

    @Test
    fun planKeepsShortTextsIntact() {
        val cache = LruArtifactCache(File(tmp.root, "cache"), 1024)
        val coordinator = StreamingCoordinator(
            render = { it.toByteArray() },
            cache = cache,
            executor = java.util.concurrent.Executors.newSingleThreadExecutor(),
        )
        val plan = coordinator.plan("Xin chào bạn.")
        assertEquals(listOf("Xin chào bạn."), plan)
    }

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

    // -------------------------------------------------- utterance buffer

    private fun buffer(windowMs: Long = 150, maxHoldMs: Long = 300) =
        UtteranceBuffer(windowMs, maxHoldMs, clock = { now })

    private var now: Long = 0

    @Test
    fun coalescesRapidLineByLineRequests() {
        val b = buffer()
        val d1 = b.submit("Trang 1.")
        assertTrue("first must hold", d1 is UtteranceBuffer.Decision.Hold)
        val d2 = b.submit("Trang 2.")
        val retry = (d2 as UtteranceBuffer.Decision.Hold).retryInMs
        assertTrue("retry within window", retry in 1..150)
    }

    @Test
    fun flushesTogetherAfterQuietWindow() {
        val b = buffer()
        b.submit("a")
        now += 160
        val d = b.onTimer()
        assertTrue(d is UtteranceBuffer.Decision.Flush)
        assertEquals(listOf("a"), (d as UtteranceBuffer.Decision.Flush).texts)
    }

    @Test
    fun forcedFlushOnMaxHold() {
        val b = buffer()
        b.submit("x")
        now += 160
        b.onTimer() // window expired -> Flush
        b.submit("y")
        now += 310
        val d = b.onTimer() // max hold exceeded -> forced Flush
        assertTrue(d is UtteranceBuffer.Decision.Flush)
        assertEquals(listOf("y"), (d as UtteranceBuffer.Decision.Flush).texts)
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

    @Test
    fun engineCatalogParsesTreeFixture() {
        val fixture = """
            {"tree":[
              {"path":"model.onnx","type":"file","size":123456},
              {"path":"model.onnx_data","type":"file","size":999},
              {"path":"README.md","type":"file","size":10},
              {"path":"g2p/lex.txt","type":"file","size":5},
              {"type":"directory","path":"voices"}
            ]}
        """.trimIndent()
        val files = EngineCatalog.parseTreeFixture(fixture)
        val paths = files.map { it.path }
        assertTrue("onnx kept", paths.contains("model.onnx"))
        assertTrue("md dropped", !paths.contains("README.md"))
        assertTrue("dir dropped", files.none { it.path == "voices" })
        assertEquals(123456L, files.first { it.path == "model.onnx" }.size)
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
