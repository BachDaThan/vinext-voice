package com.vinext.voice

import com.vinext.voice.SpeechEngine.Outcome
import com.vinext.voice.VoiceFilter.Chip
import com.vinext.voice.synth.VoiceDsp
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * A thousand voices under stress: searching them, removing packs and engines
 * while they speak, 30 s timers that fire at the worst moment, and every seed
 * on signals no model should produce. Reading in Doze needs a phone:
 * docs/ANDROID_TTS.md says how it was tried on an emulator.
 */
class BlackSwanTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A deadlock here used to be invisible: CI only saw "no output". */
    @get:Rule
    val hang = Timeout.builder()
        .withTimeout(90, TimeUnit.SECONDS)
        .withLookingForStuckThread(true)
        .build()

    private val registry = VoiceRegistry.fromJson(TestIo.asset("voices/registry.json").readText())

    /** What a model must never see: use after close, or being closed twice. */
    private inner class Model : SpeechModel {
        private var closed = false
        private var rendering = false

        override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
            synchronized(this) {
                if (closed) problems += IllegalStateException("render after close")
                rendering = true
            }
            repeat(3) {
                if (request.cancelled()) return false.also { synchronized(this) { rendering = false } }
                Thread.sleep(1)
                emit(FloatArray(400) { 0.2f })
            }
            synchronized(this) { rendering = false }
            return true
        }

        override fun close() = synchronized(this) {
            if (rendering) problems += IllegalStateException("closed while rendering")
            if (closed) problems += IllegalStateException("closed twice")
            closed = true
            open.decrementAndGet()
            Unit
        }
    }

    private val problems = ConcurrentLinkedQueue<Throwable>()
    private val open = AtomicInteger()
    private val loads = AtomicInteger()

    private val packBase = TestIo.repoFile("voices/registry.json").parentFile!!.parentFile!!.toURI().toURL().toString().trimEnd('/')

    private fun engine(idleMillis: Long = 60_000) = SpeechEngine(
        registry = registry,
        pronunciation = Pronunciation(emptyMap()),
        store = ModelStore(File(tmp.root, "models"), deleteWaitMs = 300),
        cache = LruArtifactCache(File(tmp.root, "cache"), 0),
        idleMillis = idleMillis,
        packBase = packBase,
    ) { _, _ ->
        loads.incrementAndGet()
        open.incrementAndGet()
        Model()
    }

    private fun install(store: ModelStore, id: String) {
        val file = File(tmp.root, "$id.onnx").apply { if (!exists()) writeText("x") }
        store.register(
            ModelStore.EngineSpec(id, "Apache-2.0", "t", listOf(ModelStore.FileSpec("m.onnx", file.toURI().toURL().toString()))),
        )
        store.download(id)
    }

    private fun SpeechEngine.downloadPacks() {
        registry.packs.forEach { download(it.id) }
        waitFor { registry.packs.none { downloading(it.id) } }
        registry.packs.forEach { assertNull(it.id, downloadError(it.id)) }
    }

    private fun waitFor(seconds: Int = 20, done: () -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (!done()) {
            assertTrue("timed out", System.nanoTime() < end)
            Thread.sleep(2)
        }
    }

    private object Quiet : SpeechSink {
        override fun start(sampleRate: Int) = true
        override fun write(pcm: ByteArray) = true
    }

    private fun cards(e: SpeechEngine) = e.voices().map { VoiceCard(it, e.packOf(it)) }

    // ---------------------------------------------------------- 1: search

    @Test
    fun typingFastOverAThousandVoices() {
        val e = engine().apply { downloadPacks() }
        val cards = cards(e)
        assertEquals(87 + 1000, cards.size)

        val typed = listOf(
            "lão tổ trầm khàn", "loli de thuong", "nu mien bac turbo", "Alpha", "xyzzy không có", "   ", "ma nữ - mê hoặc!",
            "😀🀄", "((((", "\\E[a-z]*$", "a".repeat(5000), "tiếng nhật kể chuyện",
        )
        val queries = typed.flatMap { q -> (1..minOf(q.length, 40)).map { q.take(it) } + q }
        fun run() = queries.map { q ->
            val t = System.nanoTime()
            VoiceFilter(q, setOf(Chip.FEMALE, Chip.ANIME, Chip.XIANXIA)).apply(cards)
            VoiceFilter(q).apply(cards)
            (System.nanoTime() - t) / 2e6
        }
        run() // let the JIT finish
        val times = run().sorted()
        println("search over 1087 voices: median %.3f ms, worst %.3f ms".format(times[times.size / 2], times.last()))
        assertTrue("typical ${times[times.size * 95 / 100]} ms", times[times.size * 95 / 100] < 10)

        // Three ways to search, the same answer (see VoiceFilter).
        val words = HashMap<String, MutableSet<Int>>()
        cards.forEachIndexed { i, c -> c.words.trim().split(' ').forEach { words.getOrPut(it) { HashSet() } += i } }
        fun byIndex(q: String) = VoiceFilter.words(q)
            .map { w -> words.filterKeys { it.startsWith(w) }.values.flatten().toSet() }
            .reduceOrNull { a, b -> a intersect b }.orEmpty().sorted().map { cards[it].id }
        fun byFolding(q: String): List<String> {
            val wanted = VoiceFilter.words(q)
            return cards.filter { c ->
                val own = VoiceFilter.words("${c.title} ${c.details} ${c.voice.entry.lang} ${c.voice.engine}")
                wanted.all { w -> own.any { it.startsWith(w) } }
            }.map { it.id }
        }
        val some = queries.filter { it.length <= 40 && VoiceFilter.words(it).isNotEmpty() }
        for (q in some) {
            val scan = VoiceFilter(q).apply(cards).map { it.id }
            assertEquals(q, byIndex(q), scan)
            assertEquals(q, byFolding(q), scan)
        }
        fun time(name: String, search: (String) -> Any) {
            val t = System.nanoTime()
            some.forEach { search(it) }
            println("  %s: %.3f ms per search".format(name, (System.nanoTime() - t) / 1e6 / some.size))
        }
        time("folding every voice") { byFolding(it) }
        time("word index") { byIndex(it) }
        time("scan of folded text") { VoiceFilter(it).apply(cards) }
    }

    @Test
    fun filtersMeanWhatTheySay() {
        val cards = cards(engine().apply { downloadPacks() })
        fun count(f: VoiceFilter, check: (VoiceCard) -> Boolean): Int {
            val found = f.apply(cards)
            assertTrue("$f", found.isNotEmpty() && found.all(check))
            assertEquals("$f misses some", cards.count(check), found.size)
            return found.size
        }
        assertEquals(cards, VoiceFilter().apply(cards))
        val men = count(VoiceFilter().toggle(Chip.MALE)) { it.gender == "male" }
        val women = count(VoiceFilter().toggle(Chip.FEMALE)) { it.gender == "female" }
        assertEquals("every card has a gender", cards.size, men + women)
        assertEquals(cards.size, VoiceFilter(chips = setOf(Chip.MALE, Chip.FEMALE)).apply(cards).size)
        assertTrue("anime has a real following",
            count(VoiceFilter(chips = setOf(Chip.ANIME))) { it.genre == "anime" } > 100)
        assertTrue("Kokoro covers the foreign chips",
            count(VoiceFilter(chips = setOf(Chip.FOREIGN))) { it.voice.engine == "kokoro" } >= 54)
        count(VoiceFilter(chips = setOf(Chip.FEMALE, Chip.ANIME, Chip.MONSTER))) {
            it.gender == "female" && it.genre in setOf("anime", "monster")
        }
        count(VoiceFilter(chips = setOf(Chip.MALE, Chip.XIANXIA), region = "bac")) {
            it.gender == "male" && it.genre in setOf("xianxia", "wuxia") && it.region == "bac"
        }
        count(VoiceFilter("mien trung", setOf(Chip.SYSTEM))) { it.genre == "system" && it.region == "trung" }
        count(VoiceFilter(pack = "pack_queen", style = "băng sơn mỹ nhân")) { it.style == "băng sơn mỹ nhân" }
        assertEquals(VoiceFilter("Loli").apply(cards), VoiceFilter("  LOLI ").apply(cards))
        assertEquals("lão tổ" , VoiceFilter("lão tổ").apply(cards), VoiceFilter("lao to").apply(cards))
        assertEquals("đ, and accents typed as marks", VoiceFilter("đêm").apply(cards), VoiceFilter("đe\u0302m").apply(cards))
        assertTrue(VoiceFilter("khong ton tai").apply(cards).isEmpty())
        assertEquals(VoiceFilter(), VoiceFilter().toggle(Chip.ANIME).toggle(Chip.ANIME))
    }

    // -------------------------------------------------- 2: 30 s of silence

    @Test
    fun theModelGoesAfterSilenceAndNotBefore() {
        val e = engine(idleMillis = 150)
        install(e.store, "vizipvoice")
        val idle = AtomicInteger()
        val listener: () -> Unit = { idle.incrementAndGet() }
        e.addIdleListener(listener)

        // A speech much longer than the timer, with pauses between requests.
        repeat(6) {
            assertEquals(Outcome.DONE, e.speak("Câu số $it, một câu đủ dài.", e.defaultVoice, object : SpeechSink {
                override fun start(sampleRate: Int) = true
                override fun write(pcm: ByteArray) = true.also { Thread.sleep(40) }
            }))
            Thread.sleep(50)
        }
        assertEquals("never unloaded in between", 1, loads.get())
        assertEquals(0, idle.get())
        waitFor { idle.get() == 1 }
        assertEquals("unloaded", 0, open.get())

        assertEquals("loads again on demand", Outcome.DONE, e.speak("Xin chào.", e.defaultVoice, Quiet))
        assertEquals(2, loads.get())
        e.removeIdleListener(listener)
        e.unloadSoon()
        waitFor { open.get() == 0 }
        assertEquals(1, idle.get())
        assertEquals(30_000L, SpeechEngine.IDLE_MILLIS)
        assertTrue(problems.toString(), problems.isEmpty())
    }

    // ----------------------------------------- 3: downloads against removals

    @Test
    fun removingWhatIsSpeakingWhileOthersDownload() {
        val e = engine(idleMillis = 3) // the timer fires all the time
        install(e.store, "piper-vi")
        install(e.store, "vizipvoice")
        val end = System.nanoTime() + 6_000_000_000L
        val spoken = AtomicInteger()
        val missing = AtomicInteger()
        fun loop(seed: Int, body: (Random) -> Unit) = Thread {
            val random = Random(seed)
            try {
                while (System.nanoTime() < end) body(random)
            } catch (t: Throwable) {
                problems += t
            }
        }.apply { start() }

        val threads = listOf(
            // Two readers, each with whatever voice is there at the moment.
            *Array(2) { n ->
                loop(n) { random ->
                    val voice = e.voices().filter { it.engine != "kokoro" }.random(random)
                    val stop = random.nextInt(10)
                    var writes = 0
                    val sink = object : SpeechSink {
                        override fun start(sampleRate: Int) = true
                        override fun write(pcm: ByteArray) = ++writes != stop
                    }
                    when (e.speak("Câu ${random.nextInt()} đang đọc thì gói bị gỡ.", voice, sink)) {
                        Outcome.MODEL_MISSING -> missing.incrementAndGet()
                        else -> spoken.incrementAndGet()
                    }
                    if (random.nextInt(4) == 0) Thread.sleep(6) // let the timer win sometimes
                }
            },
            // Somebody taps every button.
            *Array(2) { n ->
                loop(10 + n) { random ->
                    val pack = registry.packs.random(random).id
                    if (random.nextBoolean()) e.download(pack) else e.remove(pack)
                    Thread.sleep(random.nextLong(3))
                }
            },
            loop(20) { random ->
                val id = listOf("piper-vi", "vizipvoice").random(random)
                if (random.nextInt(3) == 0) e.remove(id)
                else try {
                    install(e.store, id)
                } catch (_: ModelStore.StoreException) {
                    // it is just being removed
                }
                Thread.sleep(random.nextLong(8))
            },
            // The screen that shows all this.
            loop(30) {
                registry.packs.forEach { p -> e.store.state(p.id); e.store.sizeBytes(p.id); e.outdated(p) }
                cards(e).forEach { c -> check(c.pack == null || c.voice.id.startsWith(c.pack!!.id)) }
            },
        )
        threads.forEach { it.join(60_000); assertFalse("stuck", it.isAlive) }
        assertTrue(problems.take(3).toString(), problems.isEmpty())
        assertTrue("${spoken.get()} spoken, ${missing.get()} without a model", spoken.get() > 100)

        // And everything still works.
        waitFor { registry.packs.none { e.downloading(it.id) || e.store.state(it.id) == ModelStore.State.DELETING } }
        install(e.store, "vizipvoice")
        e.downloadPacks()
        assertEquals(87 + 1000, e.voices().size)
        assertTrue(registry.packs.none(e::outdated))
        assertEquals(Outcome.DONE, e.speak("Vẫn đọc được.", e.voice(e.voices().first { e.packOf(it) != null }.id)!!, Quiet))
        waitFor { open.get() == 0 }
        println("storm: ${spoken.get()} spoken, ${missing.get()} without a model, ${loads.get()} loads, all closed")
        assertTrue(problems.toString(), problems.isEmpty())
    }

    @Test
    fun removingAPackLetsItsVoiceFinish() {
        val e = engine().apply { downloadPacks() }
        install(e.store, "vizipvoice")
        val voice = e.voices().first { e.packOf(it)?.id == "pack_xianxia" }
        val removed = CountDownLatch(1)
        val outcome = e.speak("Lão phu đã bế quan ba nghìn năm.", voice, object : SpeechSink {
            override fun start(sampleRate: Int): Boolean {
                e.remove("pack_xianxia")
                waitFor { e.store.state("pack_xianxia") == ModelStore.State.NOT_DOWNLOADED }
                removed.countDown()
                return true
            }
            override fun write(pcm: ByteArray) = true
        })
        assertTrue(removed.await(1, TimeUnit.SECONDS))
        assertEquals(Outcome.DONE, outcome)
        assertNull("gone from the list", e.voice(voice.id))
        assertEquals("a reader that still asks for it gets the default", e.defaultVoice.id, e.resolve(voice.id, "vi")!!.id)
    }

    @Test
    fun anOlderPackIsReplaced() {
        val e = engine()
        val old = File(tmp.root, "old.json").apply {
            writeText("""{"voices":[{"id":"pack_daily_an_nam_000","name":"An Nam","lang":"vi","engine":"vizipvoice","base_voice":"adam_bua","dsp":{}}]}""")
        }
        e.store.register(
            ModelStore.EngineSpec("pack_daily", "MIT", "t", listOf(ModelStore.FileSpec("pack_daily.json", old.toURI().toURL().toString()))),
        )
        e.store.download("pack_daily")
        val pack = registry.packs.first { it.id == "pack_daily" }
        assertEquals("still usable", "adam_bua", e.voice("pack_daily_an_nam_000")!!.entry.voice)
        assertTrue(e.outdated(pack))
        e.download("pack_daily")
        waitFor { !e.downloading("pack_daily") }
        assertFalse(e.outdated(pack))
        assertEquals(87 + pack.count, e.voices().size)
    }

    // ------------------------------------------------ 4: seeds at the edge

    @Test
    fun everySeedStaysCleanOnTheDevice() {
        val seeds = registry.packs.flatMap { pack ->
            val voices = JSONObject(TestIo.repoFile(pack.file).readText()).getJSONArray("voices")
            (0 until voices.length()).map { voices.getJSONObject(it) }
        }
        assertEquals(1000, seeds.size)
        val n = 4000
        val random = Random(1)
        val signals = listOf(
            FloatArray(n) { if (it / 60 % 2 == 0) 1f else -1f },
            FloatArray(n) { 40f * sin(it * 0.8f) },
            FloatArray(n) { random.nextFloat() * 2 - 1 },
            FloatArray(n) { if (it % 700 == 3) Float.NaN else if (it % 900 == 5) Float.POSITIVE_INFINITY else 0.5f },
            FloatArray(n),
            FloatArray(n) { if (it == n / 2) 1f else 0f },
            FloatArray(n) { 1f },
            FloatArray(3) { -1f },
            FloatArray(1) { 1f },
            FloatArray(0),
        )
        for (seed in seeds) {
            val dsp = VoiceDsp.fromSeed(seed.getJSONObject("dsp"))
            assertTrue(seed.getString("id"), dsp.colours && dsp.speed in 0.80..1.25 && abs(dsp.pitchSemitones) <= 6)
            for ((k, x) in signals.withIndex()) {
                val y = dsp.colour(x, if (seed.getString("engine") == "vizipvoice") 48_000 else 24_000)
                assertEquals(x.size, y.size)
                assertTrue("${seed.getString("id")} on signal $k", y.all { it.isFinite() && abs(it) <= 0.999f })
            }
        }
        val odd = VoiceDsp.fromSeed(JSONObject("""{"pitch_st":"NaN","speed":"NaN","brightness_db":99,"reverb_mix":-5}"""))
        assertEquals(VoiceDsp(brightnessDb = 6.0), odd)
    }
}
