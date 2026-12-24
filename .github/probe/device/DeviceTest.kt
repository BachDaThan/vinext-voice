package com.vinext.voice

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Debug
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The app as another app sees it: download the engines, then speak through Android's TextToSpeech. */
@org.junit.FixMethodOrder(org.junit.runners.MethodSorters.NAME_ASCENDING)
class DeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app: Context = inst.targetContext
    private fun log(s: String) { Log.i("VNX", s) }

    /** Real activity, real RecyclerView: typing and flinging through all voices. */
    @Test
    fun zTypingAndScrolling() {
        val a = inst.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.runOnMainSync { a.findViewById<android.widget.RadioGroup>(R.id.rgTab).check(R.id.tabVoices) }
        val list = a.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvVoices)
        val search = a.findViewById<android.widget.EditText>(R.id.etSearch)
        val end = System.nanoTime() + 20_000_000_000L
        while (list.adapter!!.itemCount < 1090) { check(System.nanoTime() < end) { "${list.adapter!!.itemCount} voices" }; Thread.sleep(50) }

        val slow = java.util.concurrent.CopyOnWriteArrayList<Double>()
        var begun = 0L
        inst.runOnMainSync {
            android.os.Looper.getMainLooper().setMessageLogging { line ->
                if (line.startsWith(">")) begun = System.nanoTime() else slow += (System.nanoTime() - begun) / 1e6
            }
        }
        val typing = ArrayList<Double>()
        for (text in listOf("lão tổ trầm khàn", "loli de thuong", "nu mien bac", "xyz", "")) {
            for (n in 1..maxOf(1, text.length)) inst.runOnMainSync {
                val t = System.nanoTime()
                search.setText(text.take(n))
                typing += (System.nanoTime() - t) / 1e6
            }
        }
        typing.sort()
        log("typing ${typing.size} keys: median %.1f ms, worst %.1f ms on the UI thread".format(typing[typing.size / 2], typing.last()))
        inst.waitForIdleSync()
        slow.clear()
        val frames = ArrayList<Long>()
        val tick = object : android.view.Choreographer.FrameCallback {
            override fun doFrame(t: Long) { frames += t; android.view.Choreographer.getInstance().postFrameCallback(this) }
        }
        inst.runOnMainSync { android.view.Choreographer.getInstance().postFrameCallback(tick) }
        val rows = HashSet<Int>()
        for (dir in listOf(1, -1)) while (true) {
            var more = false
            inst.runOnMainSync { list.scrollBy(0, dir * 240); more = list.canScrollVertically(dir); rows += list.childCount }
            if (!more) break
            Thread.sleep(8)
        }
        inst.runOnMainSync {
            android.view.Choreographer.getInstance().removeFrameCallback(tick)
            android.os.Looper.getMainLooper().setMessageLogging(null)
        }
        inst.waitForIdleSync()
        val ui = slow.toList().sorted()
        val gaps = frames.zipWithNext { x, y -> (y - x) / 1e6 }.sorted()
        log("scrolling 1090 rows both ways: ${rows.max()} rows exist; UI thread median %.1f, 99%% %.1f, worst %.1f ms".format(ui[ui.size / 2], ui[ui.size * 99 / 100], ui.last()))
        log("frame gaps on software graphics: median %.1f, 95%% %.1f, worst %.1f ms (${gaps.size} frames)".format(gaps[gaps.size / 2], gaps[gaps.size * 95 / 100], gaps.last()))
        assertTrue(ui.last() < 1000)
        inst.runOnMainSync { a.finish() }
    }

    @Test
    fun speaksThroughTheSystem() {
        val engine = SpeechEngine.get(app)
        inst.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        log("activity ok; device tier ${DeviceState(app).tier} strong ${DeviceState(app).strong}")
        for (id in EngineCatalog.ENGINES + engine.registry.packs.map { it.id }) {
            val t = System.nanoTime()
            engine.download(id)
            while (engine.downloading(id)) Thread.sleep(200)
            assertEquals(id, null, engine.downloadError(id))
            log("$id downloaded in ${(System.nanoTime() - t) / 1_000_000_000} s: ${EngineCatalog.formatSize(engine.store.sizeBytes(id))}")
        }
        app.getSharedPreferences(DeviceState.PREFS_NAME, 0).edit().putString(DeviceState.PREF_MODE, "force_turbo").commit()

        val ready = CountDownLatch(1)
        var status = -9
        val tts = TextToSpeech(app, { status = it; ready.countDown() }, "com.vinext.voice")
        assertTrue(ready.await(60, TimeUnit.SECONDS))
        assertEquals(TextToSpeech.SUCCESS, status)
        val voices = tts.voices
        log("voices: ${voices.size}, languages ${voices.map { it.locale.toLanguageTag() }.toSet()}")
        assertEquals(1090, voices.size)
        val parcel = android.os.Parcel.obtain()
        parcel.writeTypedList(voices.toList())
        log("binder reply of getVoices: ${parcel.dataSize() / 1024} KB of 1024")
        parcel.recycle()
        repeat(5) { assertEquals(1090, tts.voices.size) }
        val both = List(2) { java.util.concurrent.FutureTask { tts.voices.size }.also { t -> Thread(t).start() } }.map { it.get() }
        log("two readers at once see $both")

        fun say(name: String, text: String): Double {
            val file = File(app.cacheDir, "say.wav")
            val done = CountDownLatch(1)
            var error: Int? = null
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit
                override fun onDone(id: String?) = done.countDown()
                @Deprecated("x") override fun onError(id: String?) { error = -1; done.countDown() }
                override fun onError(id: String?, code: Int) { error = code; done.countDown() }
            })
            val t = System.nanoTime()
            assertEquals(TextToSpeech.SUCCESS, tts.synthesizeToFile(text, Bundle(), file, "u"))
            assertTrue("$name timed out", done.await(240, TimeUnit.SECONDS))
            assertEquals(name, null, error)
            val b = file.readBytes()
            val rate = (b[24].toInt() and 255) or ((b[25].toInt() and 255) shl 8) or ((b[26].toInt() and 255) shl 16)
            val seconds = (b.size - 44) / 2.0 / rate
            val mem = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
            log("%s: %.1f s of speech in %.1f s at %d Hz, PSS %d MB".format(name, seconds, (System.nanoTime() - t) / 1e9, rate, mem.totalPss / 1024))
            return seconds
        }
        fun use(id: String) = assertEquals(id, TextToSpeech.SUCCESS, tts.setVoice(voices.first { it.name == id }))

        val vi = "Ngày 25/12/2026, hắn bước vào sân với 3000 linh thạch. Lão giả hỏi: Ngươi là ai?"
        use("vieneu-turbo:Hải Đăng"); assertTrue(say("turbo", vi) > 4)
        use("vieneu-nano:Minh Quân"); assertTrue(say("nano", vi) > 4)
        val texts = mapOf(
            "af_heart" to "Chapter 12: the old man walked slowly. Who are you? It was 1995.",
            "bm_george" to "The meeting starts at 10:30 on March 21st, near the theatre.",
            "jf_alpha" to "今日は東京へ行きました。3人の友達と２時間ぐらい散歩しました。",
            "zf_xiaobei" to "今天天气很好，我们去公园散步吧。他每天早上7点起床。",
            "ef_dora" to "Hola, ¿cómo estás hoy? El niño tiene 1.230 euros.",
            "ff_siwis" to "Bonjour, comment allez-vous ? Les enfants ont 21 ans.",
            "hf_alpha" to "नमस्ते, आप कैसे हैं? आज १२ दिसंबर है।",
            "if_sara" to "Ciao, come stai oggi? La città è bellissima, 28 amici.",
            "pf_dora" to "Olá, tudo bem com você? O tempo está bonito hoje.",
        )
        for ((v, text) in texts) { use("kokoro:$v"); assertTrue(say(v, text) > 1.5) }
        // One voice of every pack, by language only, and Vietnamese text sent as English.
        for (v in voices.filter { it.name.count { c -> c == ':' } != 1 || it.name.startsWith("seed") }.take(3)) log("pack voice ${v.name}")
        val packVoices = voices.filter { v -> engine.voices().first { it.id == v.name }.dsp.colours }
        log("coloured pack voices: ${packVoices.size}")
        for (v in packVoices.groupBy { it.locale.language }.values.map { it.first() }) {
            tts.setVoice(v); say("pack ${v.name}", if (v.locale.language == "vi") "Xin chào các bạn." else "2026")
        }
        for (tag in listOf("vi-VN", "en-US", "en-GB", "ja-JP", "zh-CN", "es-ES", "fr-FR", "hi-IN", "it-IT", "pt-BR", "ko-KR"))
            log("$tag -> ${tts.isLanguageAvailable(Locale.forLanguageTag(tag))}")
        tts.language = Locale.US
        say("vi text as en-US", "Xin chào các bạn, hôm nay trời đẹp quá.")
        tts.setSpeechRate(1.5f); use("vieneu-turbo:Mai Anh"); say("turbo x1.5", vi)
        tts.shutdown()
        log("ALL DONE")
    }
}
