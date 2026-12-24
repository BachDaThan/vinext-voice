package com.vinext.voice

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Answers `ACTION_CHECK_TTS_DATA`. Several Android versions only let the user
 * pick an engine as the system default after this check came back.
 */
class CheckVoiceDataActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val engine = SpeechEngine.get(this)
        val (available, missing) = engine.registry.voices
            .groupBy { it.locale }
            .entries.partition { (_, voices) ->
                // Vietnamese always counts, or the engine could not be selected.
                voices.any { it.engine != EngineCatalog.KOKORO } || engine.ready(EngineCatalog.KOKORO)
            }
        setResult(
            TextToSpeech.Engine.CHECK_VOICE_DATA_PASS,
            Intent()
                .putStringArrayListExtra(
                    TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES, names(available),
                )
                .putStringArrayListExtra(
                    TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES, names(missing),
                ),
        )
        finish()
    }

    /** "vie-VNM", "eng-USA", "jpn": what the framework expects. */
    private fun names(entries: List<Map.Entry<Locale, *>>) = entries.mapTo(ArrayList()) { (locale, _) ->
        val country = if (locale.language == "vi") "VNM" else locale.isO3Country
        listOf(locale.isO3Language, country).filter { it.isNotEmpty() }.joinToString("-")
    }
}
