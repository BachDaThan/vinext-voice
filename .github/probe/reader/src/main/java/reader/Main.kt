package reader

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log

/** Queues a long text like a book reader, then does nothing: what goes on is the engine's merit. */
class Main : Activity() {
    private var tts: TextToSpeech? = null
    private fun log(s: String) { Log.i("VNXR", s) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val count = intent.getIntExtra("count", 40)
        val wait = intent.getIntExtra("wait", 0)
        val voice = intent.getStringExtra("voice")
        val run = intent.getStringExtra("run") ?: "?"
        tts = TextToSpeech(this, { status ->
            log("$run init $status")
            val t = tts!!
            if (voice != null) t.voices.firstOrNull { it.name == voice }?.let { log("$run setVoice ${t.setVoice(it)}") }
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) { log("$run start $id") }
                override fun onDone(id: String?) { log("$run done $id") }
                @Deprecated("x") override fun onError(id: String?) { log("$run error $id") }
            })
            Handler(Looper.getMainLooper()).postDelayed({
                for (i in 1..count) t.speak(
                    "Câu thứ $i. Hắn bước vào sân, nhìn lên bầu trời đầy sao và khẽ thở dài một tiếng.",
                    TextToSpeech.QUEUE_ADD, null, "$i",
                )
                log("$run queued $count")
            }, wait * 1000L)
        }, "com.vinext.voice")
    }
    override fun onDestroy() { tts?.shutdown(); log("reader closed"); super.onDestroy() }
}
