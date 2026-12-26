package com.vinext.voice

import com.vinext.voice.BatteryPolicy.Tier
import com.vinext.voice.SpeechEngine.Outcome
import com.vinext.voice.synth.OrtPiperSynthesizer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.pow
import kotlin.math.roundToInt

/** Everything between a TTS request and PCM, with the networks faked. */
class SpeechEngineTest {

    private companion object {
        /** Piper-Vi's declared output rate (22.05 kHz, VITS vais1000). */
        val ORT_PIPER_RATE = OrtPiperSynthesizer.SAMPLE_RATE

        /** Work units the fake reports per render, full quality vs light. */
        const val HEAVY_UNITS = 32
        const val LIGHT_UNITS = 16

        const val SAMPLE_RATE = 22_050
    }

    @get:Rule
    val tmp = TemporaryFolder()

    /** A deadlock fails this test in 90 s and prints the stuck thread. */
    @get:Rule
    val hang = Timeout.builder()
        .withTimeout(90, TimeUnit.SECONDS)
        .withLookingForStuckThread(true)
        .build()

    /**
     * Stand-in for the fast engine. One "unit" per render, [HEAVY_UNITS] while
     * the request is full quality and fewer when SpeechEngine asks for the
     * light pass — that is what the adaptive tests count.
     */
    private inner class FakeFastModel : SpeechModel {
        val spoken = ArrayList<Int>()
        var units = 0
        var closed = false
        var onStep: () -> Unit = {}
        var broken = false

        override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
            if (broken) error("broken model")
            check(!closed) { "used after close" }
            onStep()
            units += if (request.light) LIGHT_UNITS else HEAVY_UNITS
            spoken += request.text.length
            val samples = (request.text.length * 0.05 / request.tempo * SAMPLE_RATE).toInt()
            emit(FloatArray(samples) { i -> if (i % 40 < 20) 0.3f else -0.3f })
            return !request.cancelled()
        }

        override fun close() {
            closed = true
        }
    }

    private class Recorder(private val stopAfter: Int = Int.MAX_VALUE) : SpeechSink {
        var sampleRate = 0
        val pcm = ByteArrayOutputStream()
        val seconds get() = pcm.size() / 2.0 / sampleRate
        var writes = 0
            private set
        override fun start(sampleRate: Int): Boolean {
            this.sampleRate = sampleRate
            return true
        }

        override fun write(pcm: ByteArray): Boolean {
            this.pcm.write(pcm)
            return ++writes < stopAfter
        }
    }

    private val fast = FakeFastModel()
    private val registry = VoiceRegistry.fromJson(TestIo.asset("voices/registry.json").readText())
    private var loads = 0

    /** The quality engine and Kokoro: every chunk is three pieces of a tone. */
    private inner class FakeModel(private val sampleRate: Int) : SpeechModel {
        override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
            requests += request
            val samples = (request.text.length * 0.05 / request.tempo * sampleRate).toInt()
            repeat(3) {
                Thread.sleep(renderMillis)
                emit(FloatArray(samples / 3) { i -> if (i % 40 < 20) 0.3f else -0.3f })
            }
            return true
        }

        override fun close() = Unit
    }

    private val requests = ArrayList<SpeechModel.Request>()
    private var renderMillis = 0L

    private fun engine(
        store: ModelStore = ModelStore(File(tmp.root, "models")),
        threadCount: () -> Int = { 2 },
        clock: () -> Long = { System.nanoTime() },
        loadWithThreads: ((String, File, Int) -> SpeechModel)? = null,
        diagnostics: (String) -> Unit = {},
    ) = SpeechEngine(
        registry = registry,
        pronunciation = Pronunciation(emptyMap()),
        store = store,
        cache = LruArtifactCache(File(tmp.root, "cache"), 50_000_000),
        threadCount = threadCount,
        clock = clock,
        loadWithThreads = loadWithThreads,
        diagnostics = diagnostics,
    ) { id, _ ->
        loads++
        when (id) {
            "vizipvoice" -> FakeModel(24_000)
            "kokoro" -> FakeModel(24_000)
            else -> fast
        }
    }

    private fun SpeechEngine.also(engineId: String) = also { install(it.store, engineId, "$engineId.onnx", "x") }

    private fun install(store: ModelStore, id: String, name: String, content: String) {
        val file = File(tmp.root, "src-$name").apply { writeText(content) }
        store.register(
            ModelStore.EngineSpec(
                id, "Apache-2.0", "test",
                listOf(ModelStore.FileSpec(name, file.toURI().toURL().toString())),
            ),
        )
        store.download(id)
    }

    private fun readyEngine() = engine().also { install(it.store, "piper-vi", "x.onnx", "x") }

    private val text = "Hôm nay trời đẹp quá, chúng ta đi dạo nhé. " +
        "Ngày mai có thể trời sẽ mưa rất to cho nên đừng quên mang theo áo mưa khi ra khỏi nhà. " +
        "Còn ngày kia thì tôi chưa biết được, để xem dự báo thời tiết nói thế nào rồi hãy tính."

    @Test
    fun missingModelIsReportedBeforeAnySound() {
        val e = engine()
        val out = Recorder()
        assertEquals(Outcome.MODEL_MISSING, e.speak("Xin chào", e.defaultVoice, out))
        assertEquals(0, out.sampleRate)
    }

    @Test
    fun speaksEveryChunkWithPausesAndFreesTheModel() {
        val e = readyEngine()
        val out = Recorder()
        assertEquals(Outcome.DONE, e.speak(text, e.defaultVoice, out))
        assertEquals("Piper-Vi speaks at 22.05 kHz", ORT_PIPER_RATE, out.sampleRate)
        assertEquals(SpeechPlan.of(text).size, fast.spoken.size)
        val voiced = fast.spoken.sumOf { it * 0.05 }
        assertTrue("${out.seconds}s vs $voiced", out.seconds > voiced && out.seconds < voiced + 3)
        assertEquals(ModelStore.State.READY, e.store.state("piper-vi"))

        e.unloadIfIdle()
        assertTrue(fast.closed)
    }

    @Test
    fun aRestartedAppFindsTheModel() {
        readyEngine()
        val e = engine(ModelStore(File(tmp.root, "models")))
        assertTrue(e.ready("piper-vi"))
        assertEquals(Outcome.DONE, e.speak("Xin chào các bạn.", e.defaultVoice, Recorder()))
    }

    @Test
    fun rereadingComesFromTheCache() {
        val e = readyEngine()
        val first = Recorder().also { e.speak(text, e.defaultVoice, it) }
        val units = fast.units
        val again = Recorder().also { e.speak(text, e.defaultVoice, it) }
        assertEquals("nothing rendered again", units, fast.units)
        assertArrayEquals(first.pcm.toByteArray(), again.pcm.toByteArray())
        assertEquals(1, loads)
    }

    @Test
    fun pinnedFastEngineSurvivesVoiceAndEngineChanges() {
        val e = readyEngine().also("vizipvoice")
        e.pin("piper-vi")
        val adam = e.resolve("vizipvoice:adam", "vi")!!
        val maiAnh = e.resolve("vizipvoice:mai_anh", "vi")!!

        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào Adam.", adam, Recorder(), tier = Tier.PIPER, adaptive = false),
        )
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào Hải Đăng.", e.defaultVoice, Recorder(), tier = Tier.VIZIPVOICE, adaptive = false),
        )
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào Mai Anh.", maiAnh, Recorder(), tier = Tier.PIPER, adaptive = false),
        )
        assertEquals("the fast engine and the quality engine each load once", 2, loads)

        e.unloadIfIdle()
        assertFalse("the pinned fast engine stays resident", fast.closed)
        e.unpin("piper-vi")
        e.unloadIfIdle()
        assertTrue("unpin releases the fast engine on idle", fast.closed)
    }

    @Test
    fun previewRetentionAvoidsReloadAndHonoursItsOwner() {
        val e = engine().also("vizipvoice")
        assertEquals(0, loads)
        val oldLease = e.retainPreview("vizipvoice")
        val currentLease = e.retainPreview("vizipvoice")
        assertEquals("retention does not warm or load a model", 0, loads)

        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào preview.", e.defaultVoice, Recorder(), tier = Tier.VIZIPVOICE, adaptive = false),
        )
        assertEquals(1, loads)
        oldLease.close() // an older Activity must not release the current lease
        e.unloadIfIdle()
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào preview lần hai.", e.defaultVoice, Recorder(), tier = Tier.VIZIPVOICE, adaptive = false),
        )
        assertEquals("the current preview lease kept the engine resident", 1, loads)

        currentLease.close()
        e.unloadIfIdle()
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào preview lần ba.", e.defaultVoice, Recorder(), tier = Tier.VIZIPVOICE, adaptive = false),
        )
        assertEquals("release returns the engine to on-demand loading", 2, loads)
        currentLease.close() // closing a lease twice is harmless
    }

    @Test
    fun previewRetentionSurvivesLoadingAnotherEngine() {
        val e = engine().also("vizipvoice").also("kokoro")
        val retention = e.retainPreview("vizipvoice")
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào preview.", e.defaultVoice, Recorder(), tier = Tier.VIZIPVOICE, adaptive = false),
        )
        assertEquals(
            Outcome.DONE,
            e.speak("Hello from another engine.", e.resolve(null, "en-US")!!, Recorder()),
        )
        assertEquals(2, loads)
        e.unloadIfIdle()
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào preview lần hai.", e.defaultVoice, Recorder(), tier = Tier.VIZIPVOICE, adaptive = false),
        )
        assertEquals("loading Kokoro did not evict the preview engine", 2, loads)
        retention.close()
        e.unloadIfIdle()
    }

    @Test
    fun rateChangesTempoAndPitchDoesNot() {
        val e = readyEngine()
        val normal = Recorder().also { e.speak(text, e.defaultVoice, it) }
        val fast = Recorder().also { e.speak(text, e.defaultVoice, it, rate = 2.0) }
        val high = Recorder().also { e.speak(text, e.defaultVoice, it, pitch = 1.5) }
        assertTrue("${fast.seconds}", fast.seconds < normal.seconds * 0.7)
        assertEquals((ORT_PIPER_RATE * 1.5).roundToInt(), high.sampleRate)
        assertEquals(normal.seconds, high.seconds, 0.4)
    }

    @Test
    fun stoppingEndsRenderingAtOnce() {
        val e = readyEngine()
        assertEquals(Outcome.STOPPED, e.speak(text, e.defaultVoice, Recorder(stopAfter = 1)))
        assertEquals(ModelStore.State.READY, e.store.state("piper-vi"))

        e.unloadIfIdle()
        val g = readyEngine() // same directory: the package is already there
        var stop = false
        fast.closed = false
        fast.units = 0
        fast.onStep = { stop = true }
        assertEquals(
            Outcome.STOPPED,
            g.speak("Câu này chưa từng đọc.", g.defaultVoice, Recorder(), stopped = { stop }),
        )
        // The render in flight finishes; no further chunk starts.
        assertTrue("stopped after ${fast.units} units of one chunk", fast.units <= HEAVY_UNITS)
    }

    @Test
    fun cancelAllDoesNotWaitForAStuckRenderer() {
        val e = readyEngine()
        val rendering = CountDownLatch(1)
        val releaseRenderer = CountDownLatch(1)
        fast.onStep = {
            rendering.countDown()
            releaseRenderer.await(5, TimeUnit.SECONDS)
        }
        val outcome = arrayOfNulls<Outcome>(1)
        val request = Thread {
            outcome[0] = e.speak(text, e.defaultVoice, Recorder())
        }
        request.start()
        assertTrue("renderer did not start", rendering.await(5, TimeUnit.SECONDS))

        e.cancelAll()
        request.join(2_000)
        assertFalse("cancelled request stayed blocked", request.isAlive)
        assertEquals(Outcome.STOPPED, outcome[0])

        releaseRenderer.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!fast.closed && System.nanoTime() < deadline) {
            e.unloadIfIdle()
            Thread.sleep(10)
        }
        assertTrue("renderer cleanup did not finish", fast.closed)
    }

    @Test
    fun deletingWhileSpeakingWaitsForTheSpeaker() {
        val e = readyEngine()
        var deleted: Thread? = null
        fast.onStep = {
            if (deleted == null) {
                deleted = Thread { e.store.delete("piper-vi") }.apply { start() }
                Thread.sleep(50)
            }
        }
        assertEquals(Outcome.DONE, e.speak(text, e.defaultVoice, Recorder()))
        deleted!!.join(10_000)
        assertEquals(ModelStore.State.NOT_DOWNLOADED, e.store.state("piper-vi"))
        assertTrue(fast.closed)
        assertFalse(File(tmp.root, "models/piper-vi").exists())
    }

    @Test
    fun aBrokenModelRaisesAndReleasesThePackage() {
        val e = readyEngine()
        fast.broken = true
        try {
            e.speak(text, e.defaultVoice, Recorder())
            fail("must raise")
        } catch (ex: IllegalStateException) {
            assertEquals("broken model", ex.message)
        }
        assertEquals(ModelStore.State.READY, e.store.state("piper-vi"))
    }

    @Test
    fun everyLanguageOfTheRegistryHasAVoice() {
        val e = engine()
        assertEquals(87, e.voices().size)
        assertEquals(e.defaultVoice.id, e.resolve(null, "vi-VN")!!.id)
        assertEquals(e.defaultVoice.id, e.resolve(null, "")!!.id)
        assertEquals("piper-vi:vais1000", e.resolve("piper-vi:Adam", "vi")!!.id)
        assertEquals("kokoro:af_heart", e.resolve(null, "en-US")!!.id)
        assertEquals("en-GB", e.resolve(null, "en-GB")!!.entry.lang)
        for (lang in listOf("ja", "zh", "es", "fr", "hi", "it", "pt")) {
            assertTrue(lang, e.resolve(null, lang)!!.entry.lang.startsWith(lang))
        }
        val named = e.resolve("piper-vi:Adam", "vi")!!
        assertEquals(named.id, e.resolve(named.platformName, "vi")!!.id)
        assertNull(e.resolve(null, "de-DE"))
        assertFalse(e.canSpeak(e.defaultVoice))
        assertEquals(Outcome.MODEL_MISSING, e.speak("Hello", e.resolve(null, "en")!!, Recorder()))
    }

    @Test
    fun theTierSelectsTheQualityOrTheFastEngine() {
        val e = readyEngine()
        val haiDang = e.defaultVoice
        fun engineFor(tier: Tier) = e.voiceFor(haiDang, tier, adaptive = true)!!.engine
        assertEquals("without the quality engine", "piper-vi", engineFor(Tier.VIZIPVOICE))
        e.also("vizipvoice")
        assertEquals("vizipvoice", engineFor(Tier.VIZIPVOICE))
        assertEquals("piper-vi", engineFor(Tier.PIPER))
        // A quality-engine voice stays what the user picked.
        assertEquals("ai_han",
            e.voiceFor(e.resolve("vizipvoice:ai_han", "vi")!!, Tier.VIZIPVOICE, true)!!.entry.voice)

        for (quality in registry.voices.filter { it.engine == "vizipvoice" }) {
            val v = e.voiceFor(e.resolve(quality.id, quality.lang)!!, Tier.PIPER, true)!!
            assertEquals(quality.id, "piper-vi", v.engine)
            // piper-vi ships one speaker and no catalogue row: its gender is
            // unknown rather than inherited, so only the engine must match.
            if (v.entry.id != "piper-vi:vais1000") {
                assertEquals(quality.id, quality.gender, v.entry.gender)
            }
        }
        val adam = e.voiceFor(e.resolve("vizipvoice:adam", "vi")!!, Tier.PIPER, true)!!
        assertEquals("piper-vi:vais1000", adam.id)

        e.store.delete("piper-vi")
        assertEquals("only the quality engine is there", "vizipvoice", engineFor(Tier.PIPER))
        assertEquals("vizipvoice",
            e.voiceFor(e.resolve("vizipvoice:ai_han", "vi")!!, Tier.VIZIPVOICE, true)!!.engine)
    }

    @Test
    fun theQualityEngineStreamsAt24kHz() {
        val e = engine().also("vizipvoice")
        val out = Recorder()
        assertEquals(Outcome.DONE, e.speak(text, e.defaultVoice, out, rate = 1.25))
        assertEquals(24_000, out.sampleRate)
        assertEquals(SpeechPlan.of(text).map { it.text }, requests.map { it.text })
        assertTrue(requests.all { it.tempo == 1.25 && it.voice.voice == e.defaultVoice.entry.voice })
        assertTrue("${out.writes} writes", out.writes >= 3 * requests.size)
    }

    @Test
    fun aPhoneTooSlowForTheQualityEngineUsesTheFastOneNextTime() {
        val e = readyEngine().also("vizipvoice")
        renderMillis = 700
        e.speak(text, e.defaultVoice, Recorder(), rate = 4.0)
        assertEquals("piper-vi", e.voiceFor(e.defaultVoice, Tier.VIZIPVOICE, adaptive = true)!!.engine)
        assertEquals("the user insists", "vizipvoice", e.voiceFor(e.defaultVoice, Tier.VIZIPVOICE, adaptive = false)!!.engine)
        var selected: String? = null
        assertEquals(
            Outcome.DONE,
            e.speak(
                text, e.defaultVoice, Recorder(), rate = 4.0, adaptive = true,
                onEngineSelected = { selected = it },
            ),
        )
        assertEquals("the adaptive callback reports the fast engine too", "piper-vi", selected)
    }

    @Test
    fun pinnedWarmUpRunsSilentInferenceAndReleasesItsLease() {
        val e = readyEngine()
        e.pin("piper-vi")
        val stepped = CountDownLatch(1)
        fast.onStep = { stepped.countDown() }
        e.warmUp()
        assertTrue("warm-up did not render", stepped.await(5, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (e.store.state("piper-vi") == ModelStore.State.IN_USE &&
            System.nanoTime() < deadline
        ) Thread.sleep(10)
        assertEquals(ModelStore.State.READY, e.store.state("piper-vi"))
        assertEquals(1, fast.spoken.size)
        assertEquals(1, loads)
        e.unpin("piper-vi")
        e.unloadIfIdle()
        assertTrue(fast.closed)
    }

    @Test
    fun legacySinkGetsAnIndependentPcmCopy() {
        val source = byteArrayOf(1, 2, 3, 4)
        var retained: ByteArray? = null
        val sink = object : SpeechSink {
            override fun start(sampleRate: Int) = true
            override fun write(pcm: ByteArray): Boolean {
                retained = pcm
                return true
            }
        }
        sink.write(PcmSlice(source))
        assertTrue(retained !== source)
        assertArrayEquals(source, retained!!)
    }

    @Test
    fun pcmHandoffReusesABufferAfterTheSinkReturns() {
        val e = readyEngine()
        val identities = ArrayList<ByteArray>()
        val sink = object : SpeechSink {
            override fun start(sampleRate: Int) = true
            override fun write(pcm: ByteArray): Boolean = write(PcmSlice(pcm))
            override fun write(pcm: PcmSlice): Boolean {
                assertTrue(pcm.length <= pcm.data.size)
                identities += pcm.data
                return true
            }
        }
        assertEquals(
            Outcome.DONE,
            e.speak(text, e.defaultVoice, sink, tier = Tier.PIPER),
        )
        assertTrue("expected several PCM writes", identities.size > 1)
        val counts = java.util.IdentityHashMap<ByteArray, Int>()
        identities.forEach { counts[it] = (counts[it] ?: 0) + 1 }
        assertTrue("the released array was not reused", counts.values.any { it > 1 })
    }

    @Test
    fun ttfaMeasuresTheFirstSuccessfulPcmHandoff() {
        val times = ArrayDeque(listOf(1_000_000L, 3_500_000L))
        val e = engine(clock = { times.removeFirst() }).also("piper-vi")
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào.", e.defaultVoice, Recorder(), tier = Tier.PIPER),
        )
        assertEquals(2L, e.lastTtfaMillis())
    }

    @Test
    fun phaseDiagnosticsCoverLoadRenderDspAndFirstPcm() {
        val messages = Collections.synchronizedList(ArrayList<String>())
        val e = engine(diagnostics = { messages += it }).also("vizipvoice")
        val coloured = SpeechFx.apply(setOf(SpeechFx.REVERB), e.defaultVoice)
        assertEquals(Outcome.DONE, e.speak("Xin chào", coloured, Recorder()))
        assertTrue(messages.toString(), messages.any { it == "load vizipvoice start" })
        assertTrue(messages.toString(), messages.any { "model=vizipvoice readyMs=" in it })
        assertTrue(messages.toString(), messages.any { "renderMs=" in it })
        assertTrue(messages.toString(), messages.any { "dspMs=" in it })
        assertTrue(messages.toString(), messages.any { "audio firstPcm ttfaMs=" in it })
    }

    @Test
    fun changedThreadPolicyReloadsBetweenRenders() {
        var threads = 1
        val loaded = ArrayList<Int>()
        val e = engine(
            threadCount = { threads },
            loadWithThreads = { _, _, count ->
                loaded += count
                FakeModel(24_000)
            },
        ).also("piper-vi")
        assertEquals(Outcome.DONE, e.speak("Xin chào.", e.defaultVoice, Recorder(), tier = Tier.PIPER))
        threads = 2
        assertEquals(
            Outcome.DONE,
            e.speak("Xin chào lần hai.", e.defaultVoice, Recorder(), tier = Tier.PIPER),
        )
        assertEquals(listOf(1, 2), loaded)
    }

    @Test
    fun kokoroReadsForeignTextAsItIs() {
        val e = engine().also("kokoro")
        val out = Recorder()
        assertEquals(Outcome.DONE, e.speak("In 1995 it cost \$5. 「猫」", e.resolve(null, "en")!!, out))
        assertEquals(24_000, out.sampleRate)
        assertEquals("In 1995 it cost \$5. 「猫」", requests.single().text)
    }

    @Test
    fun aDownloadedPackAddsItsVoices() {
        val e = readyEngine()
        install(
            e.store, "pack_system", "pack_system.json",
            """{"voices":[
              {"id":"sys_1","name":"Hệ Thống","lang":"vi","gender":"male","age":"teens","style":"x",
               "engine":"piper-vi","base_voice":"vais1000",
               "dsp":{"pitch_st":12,"speed":1.0,"brightness_db":1.2,"reverb_mix":0.05,"radio":true}},
              {"id":"sys_2","name":"T","lang":"vi","gender":"male","engine":"vizipvoice",
               "base_voice":"adam_bua","dsp":{"pitch_st":-3}},
              {"id":"sys_3","name":"?","lang":"vi","engine":"vizipvoice","base_voice":"Ai đó","dsp":{}}]}""",
        )
        assertEquals("87 presets plus the pack", 89, e.voices().size)
        val v = e.resolve("sys_1", "vi")!!
        assertEquals("vais1000", v.entry.voice)
        val out = Recorder()
        assertEquals(Outcome.DONE, e.speak("Nhiệm vụ mới đã được kích hoạt.", v, out))
        assertEquals("+6 semitones at most", (ORT_PIPER_RATE * 2.0.pow(0.5)).roundToInt(),
            out.sampleRate)
        // On the fast engine a quality-engine seed keeps its colour and gets a speaker.
        val low = Recorder()
        assertEquals(Outcome.DONE, e.speak("Xin chào các bạn.", e.resolve("sys_2", "vi")!!, low))
        assertEquals((ORT_PIPER_RATE * 2.0.pow(-0.25)).roundToInt(), low.sampleRate)
    }

    @Test
    fun everyShippedSeedHasABaseVoice() {
        val e = engine()
        for (pack in registry.packs) {
            install(e.store, pack.id, "${pack.id}.json", TestIo.repoFile(pack.file).readText())
        }
        assertEquals(87 + 1000, e.voices().size)
        assertEquals("ids are unique", 1087, e.voices().map { it.id }.toSet().size)
        assertTrue(registry.packs.none(e::outdated))
    }

    @Test
    fun engineSelectionCallbackReportsTheFastEngineForAMissingPack() {
        val e = readyEngine()
        install(
            e.store, "pack_system", "pack_system.json",
            """{"voices":[
              {"id":"sys_turbo","name":"Pack","lang":"vi","gender":"male",
               "engine":"vizipvoice","base_voice":"adam_bua","dsp":{"pitch_st":-3}}]}""",
        )
        val packed = e.resolve("sys_turbo", "vi")!!
        val out = Recorder()
        var selected: String? = null
        assertEquals(
            Outcome.DONE,
            e.speak(
                "Xin chào", packed, out, tier = Tier.VIZIPVOICE, adaptive = false,
                onEngineSelected = { selected = it },
            ),
        )
        assertEquals("the missing quality engine falls back to the installed fast one", "piper-vi", selected)
        assertEquals("the pack's DSP colour is retained",
            (ORT_PIPER_RATE * 2.0.pow(-0.25)).roundToInt(), out.sampleRate)
    }

    @Test
    fun aSlowPhoneSwitchesToFewerSteps() {
        val e = readyEngine()
        // Longer than any chunk's audio, so every chunk before the switch is slow.
        fast.onStep = { Thread.sleep(2_000) }
        e.speak(text, e.defaultVoice, Recorder(), rate = 4.0)
        val chunks = fast.spoken.size
        assertTrue("$chunks chunks", chunks >= 3)
        assertEquals("two slow chunks, then the fast mode", 2 * 32 + (chunks - 2) * 16, fast.units)
    }
}
