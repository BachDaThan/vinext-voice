package com.vinext.voice.synth

import com.vinext.voice.ViNormalizer
import org.json.JSONObject
import java.io.File
import java.util.Random
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** The networks of VieNeu Turbo; [OrtTurboGraphs] runs them with ONNX Runtime. */
interface TurboGraphs : AutoCloseable {

    /** Audio embedding of [code] in [codebook], added to [into] at [offset]. */
    fun addAudioEmbedding(codebook: Int, code: Int, into: FloatArray, offset: Int)

    /** Similarity of [hidden] to every code of [codebook]. */
    fun audioLogits(codebook: Int, hidden: FloatArray): FloatArray

    /** Start an utterance with [rows] prompt embeddings; the last hidden state. */
    fun prefill(embeddings: FloatArray, rows: Int): FloatArray

    /** Feed one frame at [position]; the next hidden state. */
    fun step(embedding: FloatArray, position: Int): FloatArray

    /** Start a frame with two rows; both hidden states, one after the other. */
    fun startFrame(embeddings: FloatArray): FloatArray

    /** Feed the code just sampled; the hidden state for the next codebook. */
    fun continueFrame(embedding: FloatArray, position: Int): FloatArray

    /** Forget the audio decoded so far. */
    fun resetCodec()

    /** Decode the next frames, [codes] being frame-major; mono samples. */
    fun decode(codes: IntArray): FloatArray

    /** Abort the in-flight native run, if any (ORT terminate flag). */
    fun terminate() {}
}

/** `config.json` and the small tables of `vieneu_v3_heads.npz`. */
class TurboConfig(
    val hidden: Int,
    val codebooks: Int,
    val textEmbedding: FloatArray,
    val speakerWeight: FloatArray,
    val speakerBias: FloatArray,
    val normWeight: FloatArray,
    val normBias: FloatArray,
    val normEps: Float,
    val style: Int,
    val promptStart: Int,
    val promptEnd: Int,
    val speechStart: Int,
    val speechEnd: Int,
    val refSlot: Int,
) {
    companion object {
        fun load(dir: File): TurboConfig {
            val c = JSONObject(File(dir, "config.json").readText())
            val t = NpzReader.read(File(dir, HEADS)) { it != "audio_emb" }
            fun table(name: String) = t.getValue(name).data
            return TurboConfig(
                hidden = c.getInt("hidden_size"),
                codebooks = c.getInt("n_vq"),
                textEmbedding = table("text_emb"),
                speakerWeight = table("xvec_w"),
                speakerBias = table("xvec_b"),
                normWeight = table("xvec_ln_w"),
                normBias = table("xvec_ln_b"),
                normEps = table("xvec_ln_eps")[0],
                style = c.optInt("default_style_token_id", 16),
                promptStart = c.getInt("text_prompt_start_token_id"),
                promptEnd = c.getInt("text_prompt_end_token_id"),
                speechStart = c.getInt("speech_generation_start_token_id"),
                speechEnd = c.getInt("speech_generation_end_token_id"),
                refSlot = c.getInt("audio_ref_slot_token_id"),
            )
        }

        const val HEADS = "vieneu_v3_heads.npz"
    }
}

/**
 * VieNeu-TTS v3 Turbo: an autoregressive model that writes 12.5 codec frames
 * per second of 48 kHz audio, ported from the SDK's `OnnxV3LiteEngine`.
 * TurboModelParityTest compares it with the original on the real weights.
 */
class TurboSynthesizer(
    private val config: TurboConfig,
    private val tokenizer: TurboTokenizer,
    private val graphs: TurboGraphs,
) : AutoCloseable {

    /** Defaults of the SDK. [temperature] 0 always takes the likeliest code. */
    data class Sampling(
        val temperature: Double = 0.8,
        val topK: Int = 25,
        val topP: Double = 0.95,
        val repetitionPenalty: Float = 1.2f,
    )

    private val lock = Any()
    private var closed = false
    private val hidden = config.hidden

    /**
     * Render [phonemes] and hand the samples to [emit] piece by piece while the
     * rest is still being computed. Returns false when [cancelled] turned true.
     */
    fun synthesize(
        phonemes: String,
        voice: TurboVoice,
        sampling: Sampling = Sampling(),
        cancelled: () -> Boolean = { false },
        emit: (FloatArray) -> Unit,
    ): Boolean = synchronized(lock) {
        check(!closed) { "Turbo model was unloaded" }
        // Seeded by the text, so a sentence always sounds the same.
        val random = Random(phonemes.hashCode().toLong())
        val anchor = speakerAnchor(voice.speaker)
        val prompt = prompt(tokenizer.encode(markup(phonemes)), voice)
        val embeddings = FloatArray(prompt.size * hidden)
        prompt.forEachIndexed { row, tokens -> embed(tokens, anchor, embeddings, row * hidden) }

        val limit = min(MAX_FRAMES, SpeechGuard.maxFrames(phonemes))
        if (!SpeechGuard.checks(phonemes)) {
            graphs.resetCodec()
            val pending = ArrayList<IntArray>()
            var first = true
            val done = generate(embeddings, prompt.size, anchor, limit, sampling, random, cancelled) { frame ->
                pending += frame
                if (pending.size == if (first) FIRST_PIECE else PIECE) {
                    first = false
                    emit(decode(pending))
                    pending.clear()
                }
            }
            if (done && pending.isNotEmpty()) emit(decode(pending))
            return done
        }

        // One to three syllables: the model sometimes adds words of its own.
        // Try again until the clip has as many bursts as syllables.
        var best: FloatArray? = null
        var bestScore: SpeechGuard.Score? = null
        repeat(1 + RETRIES) {
            if (bestScore?.suspect == false) return@repeat
            val frames = ArrayList<IntArray>()
            if (!generate(embeddings, prompt.size, anchor, limit, sampling, random, cancelled) { frames += it }) {
                return false
            }
            graphs.resetCodec()
            val wav = decode(frames)
            val score = SpeechGuard.score(wav, SAMPLE_RATE, phonemes, limit, frames.size)
            if (bestScore?.let { score.betterThan(it) } != false) {
                best = wav
                bestScore = score
            }
        }
        emit(best!!)
        true
    }

    /** Runs until the end-of-speech token; its frame is kept, like the SDK. */
    private fun generate(
        embeddings: FloatArray,
        rows: Int,
        anchor: FloatArray,
        limit: Int,
        sampling: Sampling,
        random: Random,
        cancelled: () -> Boolean,
        onFrame: (IntArray) -> Unit,
    ): Boolean {
        val history = Array(config.codebooks) { RecentCodes() }
        val slot = IntArray(config.codebooks + 1).also { it[0] = config.speechStart }
        val row = FloatArray(hidden)
        var state = graphs.prefill(embeddings, rows)
        for (t in 0 until limit) {
            if (cancelled()) return false
            val codes = IntArray(config.codebooks)
            val ended = frame(state, sampling, history, random, codes)
            onFrame(codes)
            if (ended) break
            codes.copyInto(slot, 1)
            row.fill(0f)
            embed(slot, anchor, row, 0)
            state = graphs.step(row, rows + t)
        }
        return true
    }

    /** Sample the codes of one frame; true when the speech ends here. */
    private fun frame(
        state: FloatArray,
        sampling: Sampling,
        history: Array<RecentCodes>,
        random: Random,
        codes: IntArray,
    ): Boolean {
        val start = FloatArray(2 * hidden)
        state.copyInto(start)
        config.textEmbedding.copyInto(
            start, hidden, config.speechStart * hidden, (config.speechStart + 1) * hidden,
        )
        val out = graphs.startFrame(start)
        var h = out.copyOfRange(hidden, 2 * hidden)
        for (ch in codes.indices) {
            if (ch > 0) {
                val e = FloatArray(hidden)
                graphs.addAudioEmbedding(ch - 1, codes[ch - 1], e, 0)
                h = graphs.continueFrame(e, ch + 1)
            }
            val code = sample(graphs.audioLogits(ch, h), sampling, history[ch], random)
            history[ch].add(code)
            codes[ch] = code
        }
        return likeliestText(out) == config.speechEnd
    }

    /** Best text token for the first [hidden] values of [state]. */
    private fun likeliestText(state: FloatArray): Int {
        var best = 0
        var bestScore = Float.NEGATIVE_INFINITY
        for (token in 0 until config.textEmbedding.size / hidden) {
            var score = 0f
            val at = token * hidden
            for (i in 0 until hidden) score += state[i] * config.textEmbedding[at + i]
            if (score > bestScore) {
                bestScore = score
                best = token
            }
        }
        return best
    }

    private fun decode(frames: List<IntArray>): FloatArray {
        val codes = IntArray(frames.size * config.codebooks)
        frames.forEachIndexed { i, f -> f.copyInto(codes, i * config.codebooks) }
        val wav = graphs.decode(codes)
        for (i in wav.indices) wav[i] = wav[i].coerceIn(-1f, 1f)
        return wav
    }

    // ------------------------------------------------------------ prompt

    /** Rows of one text token plus one code per codebook ([NONE] = no audio). */
    private fun prompt(phonemes: IntArray, voice: TurboVoice): List<IntArray> {
        require(voice.codebooks == config.codebooks) { "voice has ${voice.codebooks} codebooks" }
        fun text(token: Int) = IntArray(config.codebooks + 1) { if (it == 0) token else NONE }
        val rows = ArrayList<IntArray>(phonemes.size + voice.frames + 3)
        rows += text(config.style)
        rows += text(config.promptStart)
        phonemes.mapTo(rows, ::text)
        rows += text(config.promptEnd)
        for (f in 0 until voice.frames) {
            rows += IntArray(config.codebooks + 1) {
                if (it == 0) config.refSlot else voice.codes[f * config.codebooks + it - 1]
            }
        }
        return rows
    }

    private fun embed(tokens: IntArray, anchor: FloatArray, into: FloatArray, offset: Int) {
        val text = tokens[0] * hidden
        for (i in 0 until hidden) into[offset + i] = config.textEmbedding[text + i] + anchor[i]
        for (ch in 0 until config.codebooks) {
            if (tokens[ch + 1] != NONE) graphs.addAudioEmbedding(ch, tokens[ch + 1], into, offset)
        }
    }

    /** The x-vector through a linear layer and a layer norm. */
    private fun speakerAnchor(speaker: FloatArray): FloatArray {
        val v = FloatArray(hidden) { h ->
            var sum = config.speakerBias[h]
            for (i in speaker.indices) sum += speaker[i] * config.speakerWeight[h * speaker.size + i]
            sum
        }
        val mean = v.average()
        val scale = 1 / sqrt(v.sumOf { (it - mean) * (it - mean) } / hidden + config.normEps)
        return FloatArray(hidden) {
            ((v[it] - mean) * scale * config.normWeight[it] + config.normBias[it]).toFloat()
        }
    }

    /** Ask ONNX Runtime to abandon the current step (QUEUE_FLUSH path). */
    fun terminate() = graphs.terminate()

    override fun close() = synchronized(lock) {
        if (!closed) {
            closed = true
            graphs.close()
        }
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        private const val NONE = -1
        private const val MAX_FRAMES = 300
        private const val RETRIES = 2

        /** Frames (80 ms each) decoded at once: a short first piece starts the
         *  sound early, longer ones cost less. */
        private const val FIRST_PIECE = 12
        private const val PIECE = 25

        /** The cue characters of ViNormalizer as the model's emotion tokens. */
        fun markup(phonemes: String): String = buildString {
            for (c in phonemes) {
                if (c in ViNormalizer.CUE_LAUGH..ViNormalizer.CUE_THROAT) {
                    append("<|emotion_").append(c - ViNormalizer.CUE_LAUGH + 1).append("|>")
                } else {
                    append(c)
                }
            }
        }

        fun sample(logits: FloatArray, s: Sampling, recent: RecentCodes, random: Random): Int {
            recent.forEach { code ->
                val x = logits[code]
                logits[code] = if (x < 0) x * s.repetitionPenalty else x / s.repetitionPenalty
            }
            if (s.temperature <= 0) return logits.indices.maxByOrNull { logits[it] }!!

            // The k largest, best first.
            val top = IntArray(min(s.topK, logits.size))
            var n = 0
            for (code in logits.indices) {
                if (n == top.size && logits[code] <= logits[top[n - 1]]) continue
                var at = if (n < top.size) n++ else n - 1
                while (at > 0 && logits[top[at - 1]] < logits[code]) {
                    top[at] = top[at - 1]
                    at--
                }
                top[at] = code
            }
            val p = DoubleArray(n) { exp((logits[top[it]] - logits[top[0]]) / s.temperature) }
            val total = p.sum()
            // Nucleus: stop once the codes before this one cover topP.
            var kept = 0
            var mass = 0.0
            while (kept < n && mass / total < s.topP) mass += p[kept++]
            var r = random.nextDouble() * mass
            for (i in 0 until kept) {
                r -= p[i]
                if (r < 0) return top[i]
            }
            return top[kept - 1]
        }

        /** Load the model directory. Throws when a file is missing or broken. */
        fun load(dir: File, threads: Int): TurboSynthesizer {
            val config = TurboConfig.load(dir)
            val tokenizer = TurboTokenizer.fromJson(File(dir, "tokenizer.json").readText())
            return TurboSynthesizer(config, tokenizer, OrtTurboGraphs(dir, threads))
        }
    }
}

/** The codes one codebook used in the last frames, for the repetition penalty. */
class RecentCodes(private val window: Int = 64) {
    private val order = java.util.ArrayDeque<Int>()
    private val count = HashMap<Int, Int>()

    fun add(code: Int) {
        order.addLast(code)
        count[code] = (count[code] ?: 0) + 1
        if (order.size > window) {
            val old = order.removeFirst()
            val left = count.getValue(old) - 1
            if (left == 0) count.remove(old) else count[old] = left
        }
    }

    fun forEach(action: (Int) -> Unit) = count.keys.forEach(action)
}

/**
 * Keeps short chunks from growing extra words, as in the SDK
 * (`max_expected_frames`, `babble_suspect`): a frame limit by phoneme length,
 * and a check that a clip has no more bursts of sound than syllables.
 */
internal object SpeechGuard {

    class Score(val suspect: Boolean, private val bursts: Int, private val frames: Int) {
        fun betterThan(o: Score) = when {
            suspect != o.suspect -> !suspect
            bursts != o.bursts -> bursts < o.bursts
            else -> frames < o.frames
        }
    }

    private const val VOWELS = "aeiouyæɐɑɒɔəɘɛɜɤɯɵøœʉʊʌɪɨɚɝᵻᵿ"
    private val CUES = ViNormalizer.CUE_LAUGH..ViNormalizer.CUE_THROAT

    private fun hasCue(phonemes: String) = phonemes.any { it in CUES }
    private fun cueOnly(phonemes: String) = hasCue(phonemes) && phonemes.none { it.isLetter() }

    fun maxFrames(phonemes: String): Int {
        val length = phonemes.count { it !in CUES }
        val cap = 24 + ceil(2.0 * length).toInt()
        if (cueOnly(phonemes)) return min(cap, 13)
        if (hasCue(phonemes)) return cap
        val syllables = maxOf(1, syllables(phonemes))
        return if (syllables <= 4 && length <= 24 * syllables) min(cap, 13 + 5 * (syllables - 1)) else cap
    }

    /** Whether [score] can judge this chunk at all. */
    fun checks(phonemes: String) =
        cueOnly(phonemes) || (!hasCue(phonemes) && syllables(phonemes) in 1..3)

    fun score(wav: FloatArray, sampleRate: Int, phonemes: String, limit: Int, frames: Int): Score {
        val hitLimit = frames >= limit - 1
        if (cueOnly(phonemes)) return Score(hitLimit, 0, frames)
        val syllables = syllables(phonemes)
        val bursts = bursts(wav, sampleRate)
        return Score(bursts > syllables || (syllables <= 2 && hitLimit), bursts, frames)
    }

    /** One per Vietnamese word; English words count their vowel groups. */
    fun syllables(phonemes: String): Int = phonemes.split(' ').sumOf { word ->
        var groups = 0
        var inVowel = false
        var consonant = true
        for (c in word) {
            when {
                c in VOWELS -> {
                    if (!inVowel && consonant) groups++
                    inVowel = true
                    consonant = false
                }
                // A stress mark after a vowel group starts another syllable.
                (c == 'ˈ' || c == 'ˌ') && groups > 0 -> {
                    inVowel = false
                    consonant = true
                }
                c in "ːˈˌ" || c.isDigit() -> inVowel = false
                else -> {
                    inVowel = false
                    consonant = true
                }
            }
        }
        if (word.any { it.isLetter() && it !in CUES }) maxOf(1, groups) else 0
    }

    fun bursts(wav: FloatArray, sampleRate: Int): Int {
        val hop = sampleRate / 100
        val level = DoubleArray(wav.size / hop) { w ->
            var sum = 0.0
            for (i in w * hop until (w + 1) * hop) sum += wav[i].toDouble() * wav[i]
            sqrt(sum / hop)
        }
        val peak = level.maxOrNull() ?: 0.0
        if (peak <= 1e-6) return 0
        val threshold = peak * 10.0.pow(-18.0 / 20)
        var count = 0
        var start = -1
        var last = -1
        for (i in level.indices) {
            if (level[i] <= threshold) continue
            if (start >= 0 && i - last > 6) {
                if (last - start >= 2) count++
                start = i
            }
            if (start < 0) start = i
            last = i
        }
        if (start >= 0 && last - start >= 2) count++
        return count
    }
}
