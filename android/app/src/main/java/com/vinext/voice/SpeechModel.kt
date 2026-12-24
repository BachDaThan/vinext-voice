package com.vinext.voice

import com.vinext.voice.g2p.G2p
import com.vinext.voice.synth.KokoroSynthesizer
import com.vinext.voice.synth.NanoSynthesizer
import com.vinext.voice.synth.NanoVoices
import com.vinext.voice.synth.Pcm
import com.vinext.voice.synth.TimeStretch
import com.vinext.voice.synth.TurboSynthesizer
import com.vinext.voice.synth.TurboVoices

/** An engine whose weights are in memory. */
interface SpeechModel : AutoCloseable {

    /** One chunk of a [SpeechPlan] or an [IntlPlan] to be spoken. */
    class Request(
        val text: String,
        val voice: RegistryVoice,
        /** 2.0 = twice as fast. */
        val tempo: Double,
        /** Trade quality for speed, where the engine can. */
        val light: Boolean,
        val cancelled: () -> Boolean,
    )

    /**
     * Render [request] and hand mono samples to [emit], in one or more pieces.
     * False when the request was cancelled.
     */
    fun render(request: Request, emit: (FloatArray) -> Unit): Boolean
}

class NanoModel(
    private val synthesizer: NanoSynthesizer,
    private val g2p: G2p,
    private val presets: NanoVoices,
) : SpeechModel {
    override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
        val wav = synthesizer.synthesize(
            g2p.convert(request.text),
            checkNotNull(presets[request.voice.voice]) { "no preset ${request.voice.voice}" },
            request.tempo,
            if (request.light) NanoSynthesizer.Quality.FAST else NanoSynthesizer.Quality.HIGH,
            request.cancelled,
        ) ?: return false
        emit(wav)
        return true
    }

    override fun close() = synthesizer.close()
}

/** Turbo speaks at its own tempo, so its output is stretched. */
class TurboModel(
    private val synthesizer: TurboSynthesizer,
    private val g2p: G2p,
    private val presets: TurboVoices,
) : SpeechModel {
    override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
        val stretch = TimeStretch(request.tempo, TurboSynthesizer.SAMPLE_RATE)
        var speaking = false
        fun pass(wav: FloatArray) {
            if (speaking) {
                if (wav.isNotEmpty()) emit(wav)
                return
            }
            // Silence before the first sound is up to SpeechEngine.
            val start = Pcm.leadingSilence(wav, TurboSynthesizer.SAMPLE_RATE) ?: return
            speaking = true
            emit(if (start == 0) wav else wav.copyOfRange(start, wav.size))
        }
        val done = synthesizer.synthesize(
            g2p.convert(request.text),
            checkNotNull(presets[request.voice.voice]) { "no preset ${request.voice.voice}" },
            cancelled = request.cancelled,
        ) { pass(stretch.push(it)) }
        if (done) pass(stretch.finish())
        return done
    }

    override fun close() = synthesizer.close()
}

class KokoroModel(
    private val synthesizer: KokoroSynthesizer,
    private val g2pFor: (lang: String) -> G2p,
) : SpeechModel {
    override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
        val phonemes = g2pFor(request.voice.lang).convert(request.text)
        if (request.cancelled()) return false
        emit(synthesizer.synthesize(phonemes, request.voice.voice, request.tempo))
        return true
    }

    override fun close() = synthesizer.close()
}
