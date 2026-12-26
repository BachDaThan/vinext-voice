package com.vinext.voice.synth

import org.json.JSONObject
import java.io.File

/**
 * Piper `vi_VN-vivos-x_low` on ONNX Runtime: one VITS pass, ~100 ms per
 * sentence on a 2020 mid-range phone. This is the "fast engine" of the registry
 * (`fast_engine: piper-vi`), used when the user asks for tốc độ or when the
 * adaptive tier decides the phone cannot afford a flow-matching render.
 *
 * Input is already phonemized IPA with tone digits (the app's Vietnamese G2P
 * produces exactly that); this class only maps symbols to ids and pads them the
 * way `piper_phonemize` does (`_ , ids, _, ids, _`) — the pad is part of the
 * model's contract, not a cosmetic detail.
 *
 * `.onnx.json` sidecar is required: it carries `phoneme_id_map`,
 * `audio.sample_rate` and the inference scales. A missing sidecar is an error,
 * never a default, so a wrong voice file cannot silently play at 22.05 vs
 * 24 kHz.
 */
class OrtPiperSynthesizer private constructor(
    private val session: OrtSupport.Session,
    val config: PiperConfig,
) : AutoCloseable {

    private val lock = Any()
    private var closed = false

    val sampleRate: Int get() = config.sampleRate

    /** Symbol ids for [ipa], padded the way the runtime expects; see [PiperConfig]. */
    fun ids(ipa: String): LongArray? = config.ids(ipa)

    /**
     * Speak [ipa]. Returns 22.05 kHz samples, or null when [cancelled] fired
     * before the pass started (a VITS pass cannot be interrupted mid-graph).
     */
    fun synthesize(
        ipa: String,
        speaker: Int = 0,
        noiseScale: Float = config.noiseScale,
        lengthScale: Float = config.lengthScale,
        noiseW: Float = config.noiseW,
        cancelled: () -> Boolean = { false },
    ): FloatArray? = synchronized(lock) {
        check(!closed) { "Piper session was closed" }
        val ids = ids(ipa) ?: throw IllegalArgumentException("no phoneme ids in: $ipa")
        if (cancelled()) return null

        val shape = longArrayOf(1, ids.size.toLong())
        OrtSupport.longs(ids, *shape).use { input ->
            OrtSupport.longs(longArrayOf(ids.size.toLong())).use { lengths ->
                OrtSupport.floats(floatArrayOf(noiseScale, lengthScale, noiseW), 3).use { scales ->
                    OrtSupport.floats(floatArrayOf(noiseScale), 1).use { noise ->
                        OrtSupport.floats(floatArrayOf(lengthScale), 1).use { length ->
                            OrtSupport.floats(floatArrayOf(noiseW), 1).use { w ->
                                OrtSupport.longs(longArrayOf(speaker.toLong())).use { sid ->
                                    val candidates = listOf(
                                        "input" to input, "input_lengths" to lengths,
                                        "scales" to scales, "noise_scale" to noise,
                                        "length_scale" to length, "noise_w" to w,
                                        "sid" to sid,
                                    )
                                    val inputs = HashMap<String, ai.onnxruntime.OnnxTensor>(8)
                                    for ((name, tensor) in candidates) {
                                        if (session.hasInput(name)) inputs[name] = tensor
                                    }
                                    require(inputs.containsKey("input")) {
                                        "piper graph has no 'input' tensor"
                                    }
                                    val result = session.run(inputs)
                                    result.use { out ->
                                        Pcm.trimAndFade(out.tensor(out.first().key).toFloats(),
                                            config.sampleRate)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun terminate() = session.terminateActive()

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            session.close()
        }
    }

    companion object {
        /** Output rate of `vi_VN-vivos-x_low` (VITS x_low, 16 kHz). */
        const val SAMPLE_RATE = 16_000

        const val MODEL = "vi_VN-vivos-x_low.onnx"
        const val CONFIG = "vi_VN-vivos-x_low.onnx.json"

        /**
         * Two files in one directory (`dir` is the model dir of the registry).
         * Piper has one speaker, so `numSpeakers` is not varied.
         */
        fun load(dir: File, threads: Int, useXnnpack: Boolean = false): OrtPiperSynthesizer {
            val model = File(dir, MODEL)
            require(model.isFile) { "missing ${model.name}" }
            val sidecar = File(dir, CONFIG)
            require(sidecar.isFile) { "missing $CONFIG" }
            val config = PiperConfig.load(sidecar)
            require(config.sampleRate == SAMPLE_RATE) {
                "sidecar says ${config.sampleRate} Hz, the engine is $SAMPLE_RATE Hz"
            }
            return OrtPiperSynthesizer(
                OrtSupport.createSession(model.absolutePath, threads, useXnnpack = useXnnpack),
                config,
            )
        }
    }
}

/** The `.onnx.json` sidecar of a piper voice. */
class PiperConfig(
    val sampleRate: Int,
    val numSpeakers: Int,
    val phonemeIdMap: Map<String, List<Long>>,
    val phonemeType: String,
    val numSymbols: Int,
    val noiseScale: Float = 0.667f,
    val lengthScale: Float = 1f,
    val noiseW: Float = 0.8f,
) {
    fun idsFor(symbol: String): List<Long> = phonemeIdMap[symbol] ?: emptyList()

    /**
     * Phoneme ids of [ipa] with the pad symbol (`_`) before, between and after
     * every phone — that is what `piper_phonemize` emits and what the graph was
     * exported with. Null when nothing mapped, so an empty sentence is a
     * deliberate no-op instead of a one-pad graph run.
     */
    fun ids(ipa: String): LongArray? {
        val pad = idsFor("_").firstOrNull() ?: 0L
        val out = ArrayList<Long>(ipa.length * 2 + 1)
        out.add(pad)
        for (ch in ipa) {
            val id = idsFor(ch.toString()).firstOrNull() ?: continue
            out.add(id)
            out.add(pad)
        }
        return if (out.size <= 1) null else out.toLongArray()
    }

    companion object {
        fun load(file: File): PiperConfig = parse(JSONObject(file.readText()))

        fun parse(root: JSONObject): PiperConfig {
            val audio = root.optJSONObject("audio")
            val map = HashMap<String, List<Long>>()
            val raw = root.optJSONObject("phoneme_id_map") ?: JSONObject()
            for (key in raw.keys()) {
                val array = raw.optJSONArray(key) ?: continue
                map[key] = (0 until array.length()).map { array.getLong(it) }
            }
            require(map.isNotEmpty()) { "phoneme_id_map is empty" }
            val inference = root.optJSONObject("inference")
            return PiperConfig(
                // PiperConfig is top-level, so the companion constant must be
                // qualified; the published x_low sidecar says 16 000 anyway.
                sampleRate = audio?.optInt("sample_rate", OrtPiperSynthesizer.SAMPLE_RATE)
                    ?: OrtPiperSynthesizer.SAMPLE_RATE,
                numSpeakers = root.optInt("num_speakers", 1),
                phonemeIdMap = map,
                phonemeType = root.optString("phoneme_type", "espeak"),
                numSymbols = root.optInt("num_symbols", map.size),
                noiseScale = inference?.optDouble("noise_scale", 0.667)?.toFloat() ?: 0.667f,
                lengthScale = inference?.optDouble("length_scale", 1.0)?.toFloat() ?: 1f,
                noiseW = inference?.optDouble("noise_w", 0.8)?.toFloat() ?: 0.8f,
            )
        }
    }
}
