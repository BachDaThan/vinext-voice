package com.vinext.voice.synth

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The Kokoro network. */
fun interface KokoroGraph : AutoCloseable {
    fun run(ids: LongArray, style: FloatArray, speed: Float): FloatArray

    override fun close() = Unit
}

/** Kokoro-82M (Apache-2.0): phonemes to 24 kHz audio in one run. */
class KokoroSynthesizer(
    private val vocab: Map<String, Long>,
    private val graph: KokoroGraph,
    /** The 256 style values of a voice for an utterance of n phonemes. */
    private val style: (voice: String, phonemes: Int) -> FloatArray,
) : AutoCloseable {

    private val lock = Any()
    private var closed = false

    /** [trim] removes the silence around the speech. */
    fun synthesize(
        phonemes: String,
        voice: String,
        speed: Double = 1.0,
        trim: Boolean = true,
    ): FloatArray = synchronized(lock) {
        check(!closed) { "Kokoro model was unloaded" }
        // One input per part; IntlPlan keeps chunks far below the limit.
        val ids = phonemes.mapNotNull { vocab[it.toString()] }
        val parts = ids.chunked(MAX_PHONEMES).map { part ->
            val framed = LongArray(part.size + 2)
            part.forEachIndexed { i, id -> framed[i + 1] = id }
            val wav = graph.run(framed, style(voice, part.size), speed.toFloat())
            for (i in wav.indices) wav[i] = wav[i].coerceIn(-1f, 1f)
            if (trim) Pcm.trimAndFade(wav, SAMPLE_RATE) else wav
        }
        val out = FloatArray(parts.sumOf { it.size })
        var at = 0
        for (part in parts) {
            part.copyInto(out, at)
            at += part.size
        }
        out
    }

    override fun close() = synchronized(lock) {
        if (!closed) {
            closed = true
            graph.close()
        }
    }

    companion object {
        const val SAMPLE_RATE = 24_000
        const val MAX_PHONEMES = 510
        const val MODEL = "model_uint8.onnx"
        private const val STYLE = 256

        fun vocabOf(tokenizerJson: String): Map<String, Long> {
            val vocab = JSONObject(tokenizerJson).getJSONObject("model").getJSONObject("vocab")
            return vocab.keys().asSequence().associateWith { vocab.getLong(it) }
        }

        /** Load the model directory. Throws when a file is missing or broken. */
        fun load(dir: File, threads: Int): KokoroSynthesizer = KokoroSynthesizer(
            vocabOf(File(dir, "tokenizer.json").readText()),
            OrtKokoroGraph(File(dir, MODEL), threads),
        ) { voice, phonemes ->
            // 510 rows of float32, one per utterance length.
            val bytes = ByteArray(STYLE * 4)
            RandomAccessFile(File(dir, "$voice.bin"), "r").use {
                it.seek((phonemes - 1L) * bytes.size)
                it.readFully(bytes)
            }
            val values = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            FloatArray(STYLE).also { values.get(it) }
        }
    }
}

private class OrtKokoroGraph(model: File, threads: Int) : KokoroGraph {

    private val session: OrtSession = OrtSupport.options(threads).use {
        OrtEnvironment.getEnvironment().createSession(model.path, it)
    }

    override fun run(ids: LongArray, style: FloatArray, speed: Float): FloatArray =
        OrtSupport.longs(ids, 1, ids.size.toLong()).use { i ->
            OrtSupport.floats(style, 1, style.size.toLong()).use { s ->
                OrtSupport.floats(floatArrayOf(speed), 1).use { v ->
                    session.run(mapOf("input_ids" to i, "style" to s, "speed" to v))
                        .use { (it[0] as OnnxTensor).toFloats() }
                }
            }
        }

    override fun close() = session.close()
}
