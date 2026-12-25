package com.vinext.voice.synth

import com.vinext.voice.ViNormalizer
import org.json.JSONObject
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/** The four VieNeu Nano networks; [OrtNanoGraphs] runs them with ONNX Runtime. */
interface NanoGraphs : AutoCloseable {

    /** Everything that stays constant while one chunk is sampled. */
    interface Conditioning : AutoCloseable

    fun encode(ids: LongArray, speaker: FloatArray, style: FloatArray): Conditioning

    /** Natural log of the chunk duration in seconds. */
    fun logDuration(cond: Conditioning): Float

    /** Flow velocity for `x` of shape [1, LATENT_DIM, frames]. */
    fun velocity(x: FloatArray, frames: Int, t: Float, cond: Conditioning): FloatArray

    fun decode(x: FloatArray, frames: Int): FloatArray

    /** Abort the in-flight native run, if any (ORT terminate flag). */
    fun terminate() {}
}

/** `config.json` + `constants.npz` of the Nano model repository. */
class NanoConfig(
    val vocab: Map<String, Long>,
    val bos: Long,
    val eos: Long,
    val framesPerSecond: Double,
    /** Emotion cue character of ViNormalizer -> vocabulary symbol. */
    val cues: Map<Char, String>,
    val nullSpeaker: FloatArray,
    val nullStyle: FloatArray,
) {
    companion object {
        private val EMOTION_TAG = Regex("<\\|emotion_(\\d)\\|>")

        fun load(dir: File): NanoConfig {
            val cfg = JSONObject(File(dir, "config.json").readText())
            val constants = NpzReader.read(File(dir, "constants.npz"))
            fun <V> table(key: String, read: (JSONObject, String) -> V): Map<String, V> {
                val o = cfg.optJSONObject(key) ?: return emptyMap()
                return o.keys().asSequence().associateWith { read(o, it) }
            }
            return NanoConfig(
                vocab = table("vocab") { o, k -> o.getLong(k) },
                bos = cfg.getLong("bos_id"),
                eos = cfg.getLong("eos_id"),
                framesPerSecond = cfg.optDouble("flow_fps", 24000.0 / 256 / 6),
                cues = table("emotion_tags") { o, k -> o.getString(k) }
                    .mapNotNull { (tag, symbol) ->
                        val k = EMOTION_TAG.matchEntire(tag)?.groupValues?.get(1)?.toInt()
                        k?.let { ViNormalizer.CUE_LAUGH + (it - 1) to symbol }
                    }.toMap(),
                nullSpeaker = constants.getValue("null_spk").data,
                nullStyle = constants.getValue("null_style").data,
            )
        }
    }
}

/**
 * VieNeu-TTS v3 Nano: a flow-matching model, 24 kHz, ported from the SDK's
 * `OnnxV3NanoEngine.infer`. NanoModelParityTest compares it with the Python
 * original on the real weights and the same noise.
 */
class NanoSynthesizer(
    private val config: NanoConfig,
    private val graphs: NanoGraphs,
) : AutoCloseable {

    /** [steps] Euler steps; [sway] < 0 spends more of them early on. */
    enum class Quality(val steps: Int, val sway: Double) { HIGH(16, 0.0), FAST(8, -1.0) }

    private val lock = Any()
    private var closed = false

    /** Unconditional context for classifier-free guidance, voice-independent. */
    private val unconditional =
        graphs.encode(longArrayOf(config.bos, config.eos), config.nullSpeaker, config.nullStyle)

    /** Phonemes to ids. Characters outside the vocabulary are dropped. */
    fun encodePhonemes(phonemes: String): LongArray {
        var s = phonemes
        for ((cue, symbol) in config.cues) s = s.replace(cue.toString(), symbol)
        val ids = ArrayList<Long>(s.length + 2)
        ids += config.bos
        var i = 0
        while (i < s.length) {
            val end = i + Character.charCount(s.codePointAt(i))
            config.vocab[s.substring(i, end)]?.let { ids += it }
            i = end
        }
        ids += config.eos
        return ids.toLongArray()
    }

    /**
     * Render one chunk to mono float samples at [SAMPLE_RATE], or null when
     * [cancelled] turned true. [noise] fills the initial latent.
     */
    fun synthesize(
        phonemes: String,
        voice: NanoVoice,
        speed: Double = 1.0,
        quality: Quality = Quality.HIGH,
        cancelled: () -> Boolean = { false },
        noise: (FloatArray) -> Unit = gaussian(phonemes),
    ): FloatArray? = synchronized(lock) {
        check(!closed) { "Nano model was unloaded" }
        graphs.encode(encodePhonemes(phonemes), voice.speaker, voice.style).use { cond ->
            val seconds = min(
                exp(graphs.logDuration(cond).toDouble()) / max(speed, 1e-3),
                MAX_CHUNK_SECONDS,
            )
            val frames = max(MIN_FRAMES, round(seconds * config.framesPerSecond).toInt())
            val x = FloatArray(LATENT_DIM * frames).also(noise)
            val times = schedule(quality)
            for (i in 0 until quality.steps) {
                if (cancelled()) return null
                val t = times[i].toFloat()
                val v = graphs.velocity(x, frames, t, cond)
                val vu = graphs.velocity(x, frames, t, unconditional)
                val dt = (times[i + 1] - times[i]).toFloat()
                for (k in x.indices) x[k] += dt * (vu[k] + GUIDANCE * (v[k] - vu[k]))
            }
            if (cancelled()) return null
            val wav = graphs.decode(x, frames)
            for (k in wav.indices) wav[k] = wav[k].coerceIn(-1f, 1f)
            Pcm.trimAndFade(wav, SAMPLE_RATE)
        }
    }

    private fun schedule(q: Quality) = DoubleArray(q.steps + 1) {
        val u = it.toDouble() / q.steps
        u + q.sway * (cos(PI / 2 * u) - 1 + u)
    }

    /** Ask ONNX Runtime to abandon the current step (QUEUE_FLUSH path). */
    fun terminate() = graphs.terminate()

    override fun close() = synchronized(lock) {
        if (!closed) {
            closed = true
            unconditional.close()
            graphs.close()
        }
    }

    companion object {
        const val SAMPLE_RATE = 24_000
        const val LATENT_DIM = 144
        private const val GUIDANCE = 3.0f
        private const val MAX_CHUNK_SECONDS = 15.0
        private const val MIN_FRAMES = 2

        /** Seeded by the text, so a sentence always sounds the same. */
        private fun gaussian(seed: String): (FloatArray) -> Unit = { x ->
            val rng = Random(seed.hashCode().toLong())
            for (i in x.indices) x[i] = rng.nextGaussian().toFloat()
        }

        /** Load the model directory. Throws when a file is missing or broken. */
        fun load(dir: File, threads: Int): NanoSynthesizer {
            val config = NanoConfig.load(dir)
            val graphs = OrtNanoGraphs(dir, threads)
            return try {
                NanoSynthesizer(config, graphs)
            } catch (t: Throwable) {
                graphs.close()
                throw t
            }
        }
    }
}
