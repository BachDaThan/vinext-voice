package com.vinext.voice

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech

/**
 * Answers `ACTION_CHECK_TTS_DATA`. Several Android versions only let the user
 * pick an engine as the system default after this check came back.
 */
class CheckVoiceDataActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(
            TextToSpeech.Engine.CHECK_VOICE_DATA_PASS,
            Intent()
                .putStringArrayListExtra(
                    TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES, arrayListOf("vie-VNM"),
                )
                .putStringArrayListExtra(
                    TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES, arrayListOf(),
                ),
        )
        finish()
    }
}
