package com.vinext.voice

import com.vinext.voice.SpeechEngine.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Cross-utterance prefetch + cancellation (Hạng mục 1.1) and Black-Swan
 * #2/#4 at the engine level, with the ONNX graphs faked by a counting
 * [SpeechModel] whose render can block until [SpeechModel.terminate]
 * releases it — the exact shape of a stuck ORT call that QUEUE_FLUSH must
 * abort without hanging the queue.
 */
class PrefetchEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A deadlock fails this test in 90 s and prints the stuck thread. */
    @get:Rule
    val hang = Timeout.builder()
        .withTimeout(90, TimeUnit.SECONDS)
        .withLookingForStuckThread(true)
        .build()

    private val registry = VoiceRegistry.fromJson(TestIo.asset("voices/registry.json").readText())

    private inner class FakeModel : SpeechModel {
        val renders = AtomicInteger(0)
        val terminations = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile
        var blocking = false
        val voiceIds = Collections.synchronizedList(ArrayList<String>())
        val chunkTexts = Collections.synchronizedList(ArrayList<String>())

        override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
            renders.incrementAndGet()
            voiceIds += request.voice.id
            chunkTexts += request.text
            entered.countDown()
            if (blocking) {
                try {
                    release.await(20, TimeUnit.SECONDS)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            if (request.cancelled()) return false
            val frames = (request.text.length * 24).coerceIn(2400, 48_000)
            emit(FloatArray(frames) { i -> if (i % 40 < 20) 0.3f else -0.3f })
            return true
        }

        override fun terminate() {
            terminations.incrementAndGet()
            release.countDown()
        }

        override fun close() = Unit
    }

    private class Recorder : SpeechSink {
        @Volatile
        var sampleRate = 0
        val pcm = ByteArrayOutputStream()
        override fun start(sampleRate: Int): Boolean {
            this.sampleRate = sampleRate
            return true
        }
        override fun write(pcm: ByteArray): Boolean {
            this.pcm.write(pcm)
            return true
        }
        fun bytes() = pcm.toByteArray()
    }

    private val fake = FakeModel()
    private val artifactCache by lazy { LruArtifactCache(File(tmp.root, "cache"), 50_000_000) }

    private fun engine(): SpeechEngine {
        val store = ModelStore(File(tmp.root, "models"))
        val engine = SpeechEngine(
            registry = registry,
            pronunciation = Pronunciation(emptyMap()),
            store = store,
            cache = artifactCache,
            threadCount = { 2 },
        ) { _, _ -> fake }
        install(engine.store)
        return engine
    }

    /**
     * Both engines, as a real phone has them: the default voice of registry.json
     * is a ViZipVoice one, while some cases force `Tier.PIPER`. Installing only
     * piper-vi made every `speak(defaultVoice)` fall through a stand-in and made
     * `prefetch` fail, which is what timed this file out.
     */
    private fun install(store: ModelStore) {
        val file = File(tmp.root, "src-m.onnx").apply { writeText("x") }
        for (id in listOf("vizipvoice", "piper-vi")) {
            store.register(
                ModelStore.EngineSpec(
                    id, "Apache-2.0", "test",
                    listOf(ModelStore.FileSpec("m.onnx", file.toURI().toURL().toString())),
                ),
            )
            store.download(id)
        }
    }

    private fun awaitTrue(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        org.junit.Assert.fail("timed out waiting for $what")
    }

    // ------------------------------------------------------------ prefetch

    @Test(timeout = 60_000)
    fun prefetchedUtteranceReplaysWithoutTouchingModel() {
        val engine = engine()
        val voice = engine.defaultVoice
        val text = "Câu này được đọc trước trong lúc câu trước đang phát."
        assertTrue(engine.prefetch(text, voice))
        awaitTrue("prefetch to finish") { engine.prefetchedCount() == 1 }
        val rendersAfterPrefetch = fake.renders.get()

        artifactCache.clear() // prove replay, not the artifact cache
        fake.blocking = true // any model touch now blocks for 20 s

        val out = Recorder()
        val started = System.nanoTime()
        val outcome = engine.speak(text, voice, out)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(Outcome.DONE, outcome)
        assertEquals(rendersAfterPrefetch, fake.renders.get())
        assertTrue("replay took ${elapsedMs}ms", elapsedMs < 10_000)
        assertEquals(24_000, out.sampleRate)
        assertTrue(out.bytes().isNotEmpty())
        assertEquals(0, engine.prefetchedCount()) // consumed by the replay
    }

    @Test(timeout = 60_000)
    fun cancelAllDuringPrefetchTerminatesModelAndDropsBuffer() {
        val engine = engine()
        val voice = engine.defaultVoice
        fake.blocking = true
        assertTrue(engine.prefetch("Đoạn này đang được đọc ngầm thì bị dừng.", voice))
        assertTrue(fake.entered.await(10, TimeUnit.SECONDS))

        engine.cancelAll() // onStop / QUEUE_FLUSH
        assertTrue("terminate() must abort the in-flight run", fake.terminations.get() >= 1)
        awaitTrue("prefetch buffer dropped") {
            engine.prefetchedCount() == 0 &&
                !engine.prefetchQueued("Đoạn này đang được đọc ngầm thì bị dừng.", voice)
        }

        // The queue is not wedged: a fresh speak completes normally.
        fake.blocking = false
        val out = Recorder()
        assertEquals(Outcome.DONE, engine.speak("Nói lại bình thường.", voice, out))
        assertTrue(out.bytes().isNotEmpty())
    }

    @Test(timeout = 60_000)
    fun cancelAllDuringLiveSpeakReturnsStoppedPromptly() {
        val engine = engine()
        val voice = engine.defaultVoice
        fake.blocking = true
        val outcome = AtomicReference<Outcome?>()
        val speaker = Thread({
            outcome.set(engine.speak("Câu dài đang phát dở thì người dùng dừng.", voice, Recorder()))
        }, "test-speaker").apply { isDaemon = true; start() }
        assertTrue(fake.entered.await(10, TimeUnit.SECONDS))

        engine.cancelAll()
        speaker.join(15_000)
        assertFalse("speak must not hang after cancelAll", speaker.isAlive)
        assertEquals(Outcome.STOPPED, outcome.get())
        assertTrue(fake.terminations.get() >= 1)
    }

    @Test(timeout = 60_000)
    fun rapidChapterSwitchingNeverDeadlocks() {
        val engine = engine()
        val voice = engine.defaultVoice
        repeat(15) { i ->
            val t = Thread({
                engine.speak("Chương $i bắt đầu ngay đây.", voice, Recorder())
            }, "switch-$i").apply { isDaemon = true; start() }
            engine.cancelAll()
            t.join(10_000)
            assertFalse("iteration $i hung", t.isAlive)
        }
        assertEquals(
            Outcome.DONE,
            engine.speak("Cuối cùng đọc bình thường.", voice, Recorder()),
        )
    }

    // ------------------------------------------------------------ black swan

    @Test(timeout = 60_000)
    fun tenThousandCharChapterWithoutPeriodsSlicesAndSpeaks() {
        val engine = engine()
        val voice = engine.defaultVoice
        // ~12_000 chars, not a single sentence terminator: the chunker must
        // still bound chunk length instead of planning one giant chunk.
        // Tokens differ per position so chunks cannot collide in the
        // artifact cache (which is keyed by chunk text).
        val text = (0 until 4000).joinToString(" ") { "t${it % 977}x" }
        val out = Recorder()
        val started = System.nanoTime()
        val outcome = engine.speak(text, voice, out)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(Outcome.DONE, outcome)
        assertTrue("renders=${fake.renders.get()}", fake.renders.get() in 50..500)
        assertTrue(out.bytes().isNotEmpty())
        assertTrue("took ${elapsedMs}ms", elapsedMs < 30_000)
    }

    @Test(timeout = 60_000)
    fun weirdInputNeverCrashesNorHangs() {
        val engine = engine()
        val voice = engine.defaultVoice
        val inputs = listOf(
            "",
            "   ",
            "😀🎉🔥 emoji không dấu câu",
            "\u0000\u0001\u0002 điều khiển",
            "\"chưa đóng ngoặc",
            "[Hệ thống chưa đóng",
            "a",
            "1234567890 toàn số không chữ",
        )
        for (input in inputs) {
            val outcome = engine.speak(input, voice, Recorder())
            assertEquals("input <$input>", Outcome.DONE, outcome)
        }
    }

    /**
     * Field regression (Galaxy A71): nano renders a whole chunk before
     * its first sample, so a long first chunk made firstPieceMs take
     * 3-7 s per reader sentence. The first chunk is cut at a clause
     * boundary (40-80 chars) so audio starts right away.
     */
    @Test(timeout = 60_000)
    fun nanoFirstPieceIsShortenedAtClauseBoundary() {
        val engine = engine()
        // registry.json has no piper-vi voices: Piper is the fast_engine of the
        // Vietnamese ones, so the voice the fast path renders is the stand-in
        // that voiceFor resolves, not a registry entry of its own.
        val fast = engine.voiceFor(engine.defaultVoice, BatteryPolicy.Tier.PIPER, adaptive = false)!!
        assertEquals("piper-vi", fast.engine)
        val text = "Chúng ta cùng nhau đi dạo trong công viên vào buổi chiều hôm nay, " +
            "rồi ghé qua quán cà phê nhỏ ở góc phố để ngồi nghỉ chân một lát."
        val out = Recorder()
        assertEquals(Outcome.DONE, engine.speak(text, fast, out, tier = BatteryPolicy.Tier.PIPER))
        assertTrue(fake.chunkTexts.isNotEmpty())
        val first = fake.chunkTexts.first()
        assertTrue(
            "first piece is ${first.length} chars: <$first>",
            first.length in 40..68,
        )
        assertTrue("first piece keeps the opening clause: <$first>", first.contains("công viên"))
        assertFalse("the tail must not be in the first piece: <$first>", first.contains("quán cà phê"))
        assertTrue(
            "the tail follows in a later chunk: ${fake.chunkTexts}",
            fake.chunkTexts.drop(1).any { it.contains("quán cà phê") },
        )
    }

    /**
     * Field regression (Galaxy A71, release build): sentences without
     * clause punctuation in the first window kept the WHOLE long chunk,
     * sending firstPieceMs back to 16-21 s. The lead piece must now be
     * force-cut at a word boundary within 40..55 chars even with no
     * comma at all (175-char comma-free sentence below).
     */
    @Test(timeout = 60_000)
    fun nanoCommaFreeLongSentenceFirstPieceIsCutAtWordBoundary() {
        val engine = engine()
        val fast = engine.voiceFor(engine.defaultVoice, BatteryPolicy.Tier.PIPER, adaptive = false)!!
        val text = "Chúng tôi lên đường từ sáng sớm khi sương còn trắng phủ khắp các " +
            "con đường nhỏ dẫn lên núi cao và ai cũng hy vọng chuyến đi này sẽ " +
            "mang lại thật nhiều kỷ niệm đẹp cho cả nhóm."
        assertTrue("sentence must be long, is ${text.length}", text.length in 160..200)
        assertFalse("sentence must be comma-free", text.contains(','))
        val out = Recorder()
        assertEquals(Outcome.DONE, engine.speak(text, fast, out, tier = BatteryPolicy.Tier.PIPER))
        assertTrue(fake.chunkTexts.size >= 2)
        val first = fake.chunkTexts.first()
        assertTrue(
            "first piece is ${first.length} chars (must be 40..55): <$first>",
            first.length in 40..55,
        )
        assertTrue(
            "cut must land on a word boundary in the source text",
            text[first.length] == ' ',
        )
        assertTrue(
            "the tail must follow in later chunks: ${fake.chunkTexts}",
            fake.chunkTexts.drop(1).any { it.contains("cho cả nhóm") },
        )
    }

    @Test(timeout = 60_000)
    fun nanoShortUtteranceKeepsSingleFirstChunk() {
        val engine = engine()
        val fast = engine.voiceFor(engine.defaultVoice, BatteryPolicy.Tier.PIPER, adaptive = false)!!
        assertEquals(Outcome.DONE,
            engine.speak("Xin chào các bạn.", fast, Recorder(), tier = BatteryPolicy.Tier.PIPER))
        assertEquals(1, fake.chunkTexts.size)
    }

    @Test(timeout = 60_000)
    fun autoCastReadsDialogueWithAnotherVoice() {
        val engine = engine()
        val base = engine.voices().first { it.entry.lang.startsWith("vi") }
        val text = "Trời đã tối hẳn. \"Ai đó không?\" cô ấy thì thầm trong đêm."
        val out = Recorder()
        assertEquals(
            Outcome.DONE,
            engine.speak(text, base, out, tier = BatteryPolicy.Tier.PIPER, autoCast = true),
        )
        val dialogueVoices = fake.chunkTexts.zip(fake.voiceIds)
            .filter { it.first.contains("ai đó", ignoreCase = true) }
            .map { it.second }
            .distinct()
        assertTrue("dialogue rendered by $dialogueVoices", dialogueVoices.isNotEmpty())
        assertTrue(
            "dialogue must differ from narration voice ${base.id}",
            dialogueVoices.any { it != base.id },
        )
    }
}
