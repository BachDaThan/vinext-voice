package com.vinext.voice.synth

import com.vinext.voice.ViNormalizer
import java.io.File
import java.util.Random
import kotlin.math.min
import kotlin.math.sqrt

/**
 * ViZipVoice on ONNX Runtime: Non-Autoregressive flow matching, 4–8 steps.
 *
 * Three graphs, exactly like the reference pipeline:
 *
 *  - `text_encoder.int8.onnx` `(tokens, prompt_tokens, prompt_features_len, speed)`
 *    -> `text_condition (1, T, 100)`
 *  - `fm_decoder.int8.onnx` `(t, x, text_condition, speech_condition, guidance)`
 *    -> velocity `(1, T, 100)`; `x += v * dt` over the Euler grid
 *  - `vocos_24khz.onnx` `(1, 100, T)` -> `(mag, cos, sin) (1, 513, T)`
 *    -> complex STFT -> ISTFT -> 24 kHz samples
 *
 * Why this replaces `vizipvoice`: no autoregressive token loop, so the cost is
 * the step count (4–8) instead of the sentence length. On a Snapdragon 730 the
 * old engine needed 16–22 s for one sentence; this one is bounded by 8 decoder
 * runs plus one vocoder run.
 *
 * Speech that has never been recorded: [ZipVoiceVoices.Prompt] comes either from
 * one of the 30 shipped presets or from a 3–8 s clone clip — the engine cannot
 * tell the difference, which is exactly the point.
 *
 * Thread-safety: one inference at a time, like the other engines here; the
 * caller (SpeechEngine) owns the render thread.
 */
class OrtZipVoiceSynthesizer private constructor(
    private val textEncoder: OrtSupport.Session,
    private val fmDecoder: OrtSupport.Session,
    private val vocoder: OrtSupport.Session,
    private val steps: Int,
    private val guidance: Float,
    private val tShift: Double,
) : AutoCloseable {

    private val lock = Any()
    private var closed = false

    /** Euler grid of the flow matcher, `t_shift` warped toward t = 0. */
    fun timestamps(steps: Int = this.steps): DoubleArray {
        val grid = DoubleArray(steps + 1) { i -> i.toDouble() / steps }
        if (tShift == 1.0) return grid
        return DoubleArray(steps + 1) { i ->
            tShift * grid[i] / (1.0 + (tShift - 1.0) * grid[i])
        }
    }

    /**
     * Render [text] in the voice of [prompt]. [cancelled] is polled between
     * decoder steps (one step is ~100 ms on a mid-range phone), so a stop
     * request costs at most one step. Returns null when cancelled.
     */
    fun synthesize(
        text: String,
        prompt: ZipVoiceVoices.Prompt,
        tokenizer: CharTokenizer,
        seed: Long = 0L,
        speed: Float = 1f,
        steps: Int = this.steps,
        cancelled: () -> Boolean = { false },
    ): FloatArray? = synchronized(lock) {
        val used = steps.coerceIn(1, 16)
        check(!closed) { "ZipVoice session was closed" }
        val ids = tokenizer.encode(text)
        if (ids.isEmpty()) throw IllegalArgumentException("no tokens in: $text")
        val promptIds = tokenizer.encode(prompt.transcript)
        if (promptIds.isEmpty()) throw IllegalArgumentException("empty prompt transcript")

        val condition = runTextEncoder(ids, promptIds, prompt.frames, speed)
        val frames = condition.size / ZIPVOICE_FEAT_DIM
        val random = Random(seed)
        var x = FloatArray(condition.size) { gaussian(random) }
        val speech = buildSpeechCondition(prompt, frames)
        val grid = timestamps(used)

        for (step in 0 until used) {
            if (cancelled()) return null
            val velocity = runDecoder(grid[step].toFloat(), x, condition, speech)
            val dt = (grid[step + 1] - grid[step]).toFloat()
            for (i in x.indices) x[i] += velocity[i] * dt
        }
        if (cancelled()) return null

        // Drop the prompt frames, undo the 0.1 feature scale, transpose to
        // (MEL_BINS, frames) for the vocoder.
        val kept = frames - prompt.frames
        if (kept <= 0) throw IllegalArgumentException("text is shorter than its prompt")
        return vocode(x, prompt.frames, kept)
    }

    private fun gaussian(random: Random): Float {
        // Box-Muller: the reference starts from standard normal noise.
        val u1 = random.nextDouble().coerceAtLeast(1e-12)
        val u2 = random.nextDouble()
        return (sqrt(-2.0 * kotlin.math.ln(u1)) * kotlin.math.cos(2.0 * Math.PI * u2)).toFloat()
    }

    private fun runTextEncoder(ids: IntArray, promptIds: IntArray, promptFrames: Int,
                               speed: Float): FloatArray {
        val shape = longArrayOf(1, ids.size.toLong())
        val promptShape = longArrayOf(1, promptIds.size.toLong())
        OrtSupport.longs(ids.map { it.toLong() }.toLongArray(), *shape).use { tokens ->
            OrtSupport.longs(promptIds.map { it.toLong() }.toLongArray(), *promptShape).use { prompt ->
                OrtSupport.longs(longArrayOf(promptFrames.toLong())).use { promptLen ->
                    OrtSupport.floats(floatArrayOf(speed), 1).use { speedTensor ->
                        val result = textEncoder.run(
                            mapOf(
                                "tokens" to tokens, "prompt_tokens" to prompt,
                                "prompt_features_len" to promptLen, "speed" to speedTensor,
                            ),
                        )
                        result.use { out -> out.tensor(out.first().key).toFloats() }
                    }
                }
            }
        }
    }

    private fun runDecoder(t: Float, x: FloatArray, condition: FloatArray,
                           speech: FloatArray): FloatArray {
        val shape = longArrayOf(1, (condition.size / ZIPVOICE_FEAT_DIM).toLong(),
            ZIPVOICE_FEAT_DIM.toLong())
        OrtSupport.floats(floatArrayOf(t), 1).use { time ->
            OrtSupport.floatsReusable(x, *shape).use { noise ->
                OrtSupport.floatsReusable(condition, *shape).use { text ->
                    OrtSupport.floatsReusable(speech, *shape).use { prompt ->
                        OrtSupport.floats(floatArrayOf(guidance), 1).use { guide ->
                            val result = fmDecoder.run(
                                mapOf(
                                    "t" to time.tensor, "x" to noise.tensor,
                                    "text_condition" to text.tensor,
                                    "speech_condition" to prompt.tensor,
                                    "guidance_scale" to guide,
                                ),
                            )
                            result.use { out -> out.tensor(out.first().key).toFloats() }
                        }
                    }
                }
            }
        }
    }

    private fun buildSpeechCondition(prompt: ZipVoiceVoices.Prompt, frames: Int): FloatArray {
        val out = FloatArray(frames * ZIPVOICE_FEAT_DIM)
        val keep = min(prompt.frames, frames)
        for (f in 0 until keep) {
            for (m in 0 until ZIPVOICE_FEAT_DIM) {
                out[f * ZIPVOICE_FEAT_DIM + m] = prompt.features[f][m]
            }
        }
        return out
    }

    private fun vocode(x: FloatArray, drop: Int, kept: Int): FloatArray {
        val mel = Array(ZipVoiceFrontEnd.MEL_BINS) { m ->
            FloatArray(kept) { f ->
                x[(drop + f) * ZIPVOICE_FEAT_DIM + m] / ZipVoiceFrontEnd.FEAT_SCALE
            }
        }
        val flat = FloatArray(ZipVoiceFrontEnd.MEL_BINS * kept)
        for (m in 0 until ZipVoiceFrontEnd.MEL_BINS) {
            for (f in 0 until kept) flat[m * kept + f] = mel[m][f]
        }
        val shape = longArrayOf(1, ZipVoiceFrontEnd.MEL_BINS.toLong(), kept.toLong())
        val tensors = OrtSupport.floatsReusable(flat, *shape).use { input ->
            val result = vocoder.run(mapOf("input" to input.tensor))
            result.use { out ->
                val names = out.map { it.key }
                val mag = out.tensor(names[0]).toFloats()
                val cos = out.tensor(names[1]).toFloats()
                val sin = out.tensor(names[2]).toFloats()
                Triple(mag, cos, sin)
            }
        }
        // (1, 513, frames) -> (frames, 513) complex, then ISTFT.
        val bins = ZipVoiceFrontEnd.BINS
        val real = Array(kept) { f -> FloatArray(bins) { b -> tensors.first[b * kept + f] * tensors.second[b * kept + f] } }
        val imag = Array(kept) { f -> FloatArray(bins) { b -> tensors.first[b * kept + f] * tensors.third[b * kept + f] } }
        val audio = ZipVoiceFrontEnd.istft(real, imag)
        return Pcm.trimAndFade(ZipVoiceFrontEnd.trimSilence(audio), ZipVoiceFrontEnd.SAMPLE_RATE)
    }

    fun terminate() {
        textEncoder.terminateActive()
        fmDecoder.terminateActive()
        vocoder.terminateActive()
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            textEncoder.close()
            fmDecoder.close()
            vocoder.close()
        }
    }

    companion object {
        /** Base output rate of the engine (24 kHz — Vocos mel band). */
        const val SAMPLE_RATE = ZipVoiceFrontEnd.SAMPLE_RATE

        /** Feature dimension of the flow matcher (100-bin log-mel). */
        const val ZIPVOICE_FEAT_DIM = ZipVoiceFrontEnd.MEL_BINS

        /** Flow-matching steps: 4 = fastest, 8 = the reference default. */
        const val STEPS_FAST = 4
        const val STEPS_DEFAULT = 8

        /** Files the engine opens inside the downloaded model directory. */
        const val TEXT_ENCODER = "text_encoder.int8.onnx"
        const val FM_DECODER = "fm_decoder.int8.onnx"
        const val VOCODER = "vocos_24khz.onnx"
        const val TOKENS = "tokens.txt"

        /**
         * Open the engine from a ModelStore directory; XNNPACK is opt-in
         * (OrtSupport policy) because a native abort inside a provider cannot
         * be caught, and the INT8 graphs already run on the CPU EP.
         */
        fun load(dir: File, threads: Int, steps: Int = STEPS_DEFAULT,
                 useXnnpack: Boolean = false): OrtZipVoiceSynthesizer {
            val encoder = OrtSupport.createSession(
                File(dir, TEXT_ENCODER).absolutePath, threads,
                quantized = true, useXnnpack = useXnnpack,
            )
            val decoder = try {
                OrtSupport.createSession(
                    File(dir, FM_DECODER).absolutePath, threads,
                    quantized = true, useXnnpack = useXnnpack,
                )
            } catch (t: Throwable) {
                encoder.close()
                throw t
            }
            val vocoder = try {
                OrtSupport.createSession(File(dir, VOCODER).absolutePath, threads)
            } catch (t: Throwable) {
                encoder.close()
                decoder.close()
                throw t
            }
            return OrtZipVoiceSynthesizer(
                encoder, decoder, vocoder,
                steps = steps.coerceIn(1, 16), guidance = 1.0f, tShift = 0.5,
            )
        }

        /** Normalize with the shared Vietnamese pipeline before tokenizing. */
        fun text(utterance: String): String = ViNormalizer.normalize(utterance)
    }
}

/**
 * `tokens.txt` of the zipvoice package: one character per line plus its id.
 * A single-field line is the space token (that is how the file stores it).
 */
class CharTokenizer private constructor(private val table: Map<Char, Int>) {

    fun encode(text: String): IntArray {
        val out = ArrayList<Int>(text.length)
        for (ch in text) table[ch]?.let { out.add(it) }
        return out.toIntArray()
    }

    val size: Int get() = table.size

    companion object {
        fun parse(text: String): CharTokenizer {
            val table = HashMap<Char, Int>()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                val fields = line.split(' ')
                if (fields.size == 1) {
                    fields[0].toIntOrNull()?.let { table[' '] = it }
                } else {
                    val id = fields.last().toIntOrNull() ?: continue
                    val symbol = line.substring(0, line.length - fields.last().length).trimEnd()
                    if (symbol.length == 1) table[symbol[0]] = id
                }
            }
            require(table.isNotEmpty()) { "empty token table" }
            return CharTokenizer(table)
        }

        fun load(dir: File): CharTokenizer =
            parse(File(dir, OrtZipVoiceSynthesizer.TOKENS).readText())
    }
}
