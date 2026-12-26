package com.vinext.voice

import com.vinext.voice.g2p.G2p
import com.vinext.voice.synth.CharTokenizer
import com.vinext.voice.synth.CloneStore
import com.vinext.voice.synth.KokoroSynthesizer
import com.vinext.voice.synth.OrtPiperSynthesizer
import com.vinext.voice.synth.OrtZipVoiceSynthesizer
import com.vinext.voice.synth.Pcm
import com.vinext.voice.synth.TimeStretch
import com.vinext.voice.synth.ZipVoiceVoices
import java.io.File
import java.util.concurrent.ConcurrentHashMap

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
 *  rest of the chunk is still being copied/queued. 2400 samples is 100 ms at
 *  24 kHz (ViZipVoice, Kokoro) and 109 ms at 22.05 kHz (Piper-Vi), which keeps
 *  the first piece short without creating thousands of Binder calls. */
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

/**
 * Piper-Vi: one VITS pass at 22.05 kHz. The phone's G2P supplies IPA with tone
 * digits; tempo is expressed as the model's own `length_scale`, so no resampler
 * or stretcher sits on the latency path (~100 ms per sentence).
 */
class PiperModel(
    private val synthesizer: OrtPiperSynthesizer,
    private val g2p: G2p,
) : SpeechModel {
    override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
        val ipa = g2p.convert(request.text)
        if (request.cancelled() || ipa.isBlank()) return !request.cancelled()
        // 2.0x = half the length scale; clamp so a 3x setting cannot make the
        // graph emit an empty mel.
        val lengthScale = (1.0 / request.tempo.coerceIn(0.5, 3.0)).toFloat()
        val wav = synthesizer.synthesize(
            ipa, lengthScale = lengthScale, cancelled = request.cancelled,
        ) ?: return false
        return emitChunked(wav, request.cancelled, emit)
    }

    override fun terminate() = synthesizer.terminate()

    override fun close() = synthesizer.close()
}

/**
 * ViZipVoice: near-natural prosody plus instant cloning. The prompt (30 shipped
 * presets or the user's own 3–8 s clip) is mel-encoded once and cached per
 * voice: computing it is a full STFT of the reference, which is cheap next to a
 * single decoder step but pointless to repeat for every sentence of a chapter.
 *
 * Text is *not* phonemized — the model is character-based — so the normalized
 * Vietnamese sentence goes straight to the tokenizer.
 */
class ZipVoiceModel(
    private val synthesizer: OrtZipVoiceSynthesizer,
    private val presets: ZipVoiceVoices,
    private val tokenizer: CharTokenizer,
    private val clones: CloneStore? = null,
) : SpeechModel {

    private val prompts = ConcurrentHashMap<String, ZipVoiceVoices.Prompt>()

    /** Resolve the prompt of [voice]; presets by index, clones by name. */
    internal fun promptFor(voice: RegistryVoice): ZipVoiceVoices.Prompt {
        val key = voice.voice.ifEmpty { voice.id }
        prompts[key]?.let { return it }
        val prompt = buildPrompt(voice, key)
            ?: throw IllegalStateException("no reference clip for voice $key")
        return prompts.putIfAbsent(key, prompt) ?: prompt
    }

    private fun buildPrompt(voice: RegistryVoice, key: String): ZipVoiceVoices.Prompt? {
        val index = voice.presetIndex
        val clip = if (index != null) presets.clipAt(index) else clones?.file(key)
        val transcript = if (index != null) presets.transcriptAt(index)
        else readTranscript(clones?.transcriptFile(key))
        if (clip == null || transcript.isBlank()) return null
        return ZipVoiceVoices.prompt(clip, key, transcript)?.also { cached ->
            if (voice.clone && index == null) {
                // A clone that no longer validates (deleted or truncated file)
                // must not be silently replaced by preset 0: it fails here.
                check(cached.frames > 0) { "clone $key is empty" }
            }
        }
    }

    private fun readTranscript(file: File?): String =
        if (file != null && file.isFile) file.readText().trim() else ""

    override fun render(request: SpeechModel.Request, emit: (FloatArray) -> Unit): Boolean {
        val prompt = promptFor(request.voice)
        val text = OrtZipVoiceSynthesizer.text(request.text)
        if (text.isBlank()) return !request.cancelled()
        // The flow matcher runs at its own tempo, so the user's speed setting is
        // applied by the stretcher (same approach the retired engine used).
        val stretch = TimeStretch(request.tempo, OrtZipVoiceSynthesizer.SAMPLE_RATE)
        val steps = if (request.light) OrtZipVoiceSynthesizer.STEPS_FAST
        else OrtZipVoiceSynthesizer.STEPS_DEFAULT
        val wav = synthesizer.synthesize(
            text, prompt, tokenizer, steps = steps, cancelled = request.cancelled,
        ) ?: return false
        // Drop the lead-in silence here: the engine cannot know where the first
        // word starts, and SpeechEngine starts playing at the first sample.
        val start = Pcm.leadingSilence(wav, OrtZipVoiceSynthesizer.SAMPLE_RATE) ?: return true
        val trimmed = if (start == 0) wav else wav.copyOfRange(start, wav.size)
        if (request.cancelled()) return false
        // The stretcher buffers, so its tail has to be flushed before returning.
        for (piece in arrayOf(stretch.push(trimmed), stretch.finish())) {
            if (piece.isNotEmpty()) emit(piece)
        }
        return !request.cancelled()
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
