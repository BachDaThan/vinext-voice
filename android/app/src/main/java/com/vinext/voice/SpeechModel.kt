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

    /**
     * Abort any in-flight native inference as soon as ONNX Runtime checks
     * its terminate flag. Called on QUEUE_FLUSH / onStop so a cancelled
     * utterance never blocks its successor behind a full-chunk run.
     * Default: nothing (pure-Kotlin fakes and future models opt in).
     */
    fun terminate() {}
}

/** Emit decoded PCM in small pieces so a callback can start playing while the
 *  rest of the chunk is still being copied/queued. The sample rate of both
 *  Nano and Kokoro is 24 kHz; 100 ms keeps the first piece short without
 *  creating thousands of Binder calls. */
internal fun emitChunked(
    wav: FloatArray,
    cancelled: () -> Boolean,
    emit: (FloatArray) -> Unit,
): Boolean {
    val pieceSamples = 2_400
    if (wav.isEmpty()) {
        if (cancelled()) return false
        emit(wav)
        return true
    }
    var offset = 0
    while (offset < wav.size) {
        if (cancelled()) return false
        val end = minOf(offset + pieceSamples, wav.size)
        emit(wav.copyOfRange(offset, end))
        offset = end
    }
    return true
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
        // The flow matcher must finish its latent before Nano's decoder can
        // produce samples. Once decoded, do not hold the whole PCM chunk back
        // from the callback; true latent streaming needs a streaming decoder.
        return emitChunked(wav, request.cancelled, emit)
    }

    override fun terminate() = synthesizer.terminate()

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

    override fun terminate() = synthesizer.terminate()

    override fun close() = synthesizer.close()
}

class KokoroModel(
    private val synthesizer: KokoroSynthesizer,
    private val g2pFor: (lang: String) -> G2p,
) : SpeechModel {
    override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
        val phonemes = g2pFor(request.voice.lang).convert(request.text)
        if (request.cancelled()) return false
        val wav = synthesizer.synthesize(phonemes, request.voice.voice, request.tempo)
        return emitChunked(wav, request.cancelled, emit)
    }

    override fun terminate() = synthesizer.terminate()

    override fun close() = synthesizer.close()
}
