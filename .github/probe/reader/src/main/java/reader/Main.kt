package reader

import android.app.Activity
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.util.concurrent.LinkedBlockingQueue

/** A dubbing app: every line has its own voice and effect, by parameters only. */
class Main : Activity() {
    private lateinit var tts: TextToSpeech
    private val done = LinkedBlockingQueue<String>()
    @Volatile private var rate = 0
    @Volatile private var begun = 0L

    private fun log(s: String) { Log.i("VNXR", s) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        start()
    }
    override fun onNewIntent(i: android.content.Intent) { super.onNewIntent(i); setIntent(i); start() }

    private fun start() {
        val what = intent.getStringExtra("run")
        tts = TextToSpeech(this, {
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit
                override fun onDone(id: String?) { done.add("done") }
                @Deprecated("x") override fun onError(id: String?) { done.add("ERROR") }
                override fun onError(id: String?, code: Int) { done.add("ERROR $code") }
                override fun onBeginSynthesis(id: String?, sr: Int, f: Int, ch: Int) { rate = sr; begun = System.nanoTime() }
            })
            Thread { try { if (what == "fx") fx() else line("temp $what", "Trời hôm nay nóng $what quá.", "vieneu-turbo:Hải Đăng", null) } catch (e: Throwable) { log("FAILED $e") }; log("END $what") }.start()
        }, "com.vinext.voice")
    }

    private fun line(name: String, text: String, voice: String, fx: String?, legacy: Boolean = false): Int {
        val file = File(cacheDir, "x.wav").apply { delete() }
        done.clear()
        val t = System.nanoTime()
        if (legacy) {
            @Suppress("DEPRECATION")
            tts.synthesizeToFile(text, hashMapOf("utteranceId" to "u", "com.vinext.voice:fx" to fx), file.path)
        } else {
            val b = Bundle()
            b.putString("voiceName", voice)
            if (fx != null) b.putString("fx", fx)
            tts.synthesizeToFile(text, b, file, "u")
        }
        val r = done.take()
        val ms = (System.nanoTime() - t) / 1_000_000
        val hash = if (file.exists()) file.readBytes().contentHashCode() else 0
        log("$name: $r, $rate Hz, ${file.length()} B, $ms ms, #$hash")
        return hash
    }

    private fun fx() {
        val a = "Mình phải làm sao đây? Có nên nói thật với cô ấy không?"
        val hd = "vieneu-turbo:Hải Đăng"
        line("warm up", "Bắt đầu.", hd, null)
        val h = listOf(null, "reverb", "radio", "bright", "reverb,bright", "nonsense", null).map { line("fx=$it", a, hd, it) }
        log("CHECK distinct=${h.take(5).toSet().size == 5} unknownIsPlain=${h[0] == h[5]} plainAgain=${h[0] == h[6]}")
        val v = tts.voices.first { it.name == hd }
        log("setVoice ${tts.setVoice(v)}")
        val l = line("HashMap radio", a, hd, "radio", legacy = true)
        log("CHECK legacy=${l == h[2]}")
        val t = System.nanoTime(); repeat(10) { tts.voices.size }; log("getVoices: ${(System.nanoTime() - t) / 10_000_000} ms each, ${tts.voices.size}")
        val cast = tts.voices.map { it.name }.filter { it.startsWith("pack_") }.shuffled(java.util.Random(4)).take(60)
        for (n in cast.filter { "pack_intl" !in it && "pack_world" !in it }.take(14)) line(n, "Ta đã trở lại.", n, if (n.length % 2 == 0) "reverb" else null)
    }
}
