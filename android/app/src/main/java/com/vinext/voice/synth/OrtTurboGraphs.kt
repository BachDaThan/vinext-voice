package com.vinext.voice.synth

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel

/**
 * [TurboGraphs] on ONNX Runtime. The attention caches never leave native
 * memory: the outputs of one step are the inputs of the next one.
 */
class OrtTurboGraphs(dir: File, threads: Int) : TurboGraphs {

    private val env = OrtEnvironment.getEnvironment()
    private val opened = ArrayList<AutoCloseable>()

    private val layers: Int
    private val hidden: Int
    private val codebooks: Int
    private val emptyCache: OnnxTensor

    private val prefill: OrtSupport.Session
    private val decodeStep: OrtSupport.Session
    private val acoustic: OrtSupport.Session
    private val codec: OrtSupport.Session
    private val matMul: OrtSupport.Session

    private val audioEmbedding: FloatBuffer
    private val audioRows: Int
    private val audioTables: List<OnnxTensor>

    /** Last run of the backbone, of the frame decoder and of the codec. */
    private var backbone: OrtSession.Result? = null
    private var frame: OrtSession.Result? = null
    private var decoded: OrtSession.Result? = null

    private class State(val input: String, val output: String, val shape: LongArray, val initial: Int?)
    private val codecStates: List<State>
    private val codecStart: Map<String, OnnxTensor>

    init {
        try {
            val config = JSONObject(File(dir, "config.json").readText())
            layers = config.getInt("num_hidden_layers")
            hidden = config.getInt("hidden_size")
            codebooks = config.getInt("n_vq")
            check(config.optInt("local_num_hidden_layers", 1) == 1) { "unsupported frame decoder" }
            val heads = config.optInt("local_num_attention_heads", 8)
            emptyCache = keep(
                OrtSupport.floats(FloatArray(0), 1, heads.toLong(), 0, (hidden / heads).toLong()),
            )

            fun open(name: String, quantized: Boolean = false) = keep(
                OrtSupport.createSession(File(dir, name).path, threads, quantized = quantized),
            )
            prefill = open("vieneu_prefill.onnx", quantized = true)
            decodeStep = open("vieneu_decode_step.onnx", quantized = true)
            acoustic = open("vieneu_acoustic_cached.onnx", quantized = true)
            codec = open("moss_audio_tokenizer_decode_step.onnx")
            matMul = keep(OrtSupport.createSession(MAT_MUL, threads))

            // 50 MB: mapped from a file instead of living on the Java heap.
            val table = File(dir, "audio_emb.f32")
            if (!table.exists()) NpzReader.extract(File(dir, TurboConfig.HEADS), "audio_emb", table)
            val mapped = RandomAccessFile(table, "r").use {
                it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length())
            }.order(ByteOrder.nativeOrder())
            audioEmbedding = mapped.asFloatBuffer()
            val bytes = mapped.capacity() / codebooks
            audioRows = bytes / 4 / hidden
            audioTables = List(codebooks) { ch ->
                mapped.position(ch * bytes)
                mapped.limit((ch + 1) * bytes)
                val slice = mapped.slice().order(ByteOrder.nativeOrder())
                mapped.clear()
                keep(
                    OnnxTensor.createTensor(
                        env, slice, longArrayOf(audioRows.toLong(), hidden.toLong()), OnnxJavaType.FLOAT,
                    ),
                )
            }

            codecStates = codecStates(File(dir, "codec_browser_onnx_meta.json"))
            codecStart = codecStates.associate { s ->
                val size = s.shape.fold(1L) { a, b -> a * b }.toInt()
                s.input to keep(
                    if (s.initial == null) OrtSupport.floats(FloatArray(size), *s.shape)
                    else OrtSupport.ints(IntArray(size) { s.initial }, *s.shape),
                )
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun <T : AutoCloseable> keep(resource: T): T = resource.also { opened += it }

    private fun codecStates(meta: File): List<State> {
        val spec = JSONObject(meta.readText()).getJSONObject("streaming_decode")
        val out = ArrayList<State>()
        fun JSONObject.state(name: String, shape: String, initial: Int?) {
            val dims = getJSONArray(shape)
            out += State(
                getString("${name}input_name"), getString("${name}output_name"),
                LongArray(dims.length()) { dims.getLong(it) }, initial,
            )
        }
        val offsets = spec.getJSONArray("transformer_offsets")
        for (i in 0 until offsets.length()) offsets.getJSONObject(i).state("", "shape", 0)
        val caches = spec.getJSONArray("attention_caches")
        for (i in 0 until caches.length()) {
            with(caches.getJSONObject(i)) {
                state("offset_", "offset_shape", 0)
                state("cached_keys_", "cache_shape", null)
                state("cached_values_", "cache_shape", null)
                state("cached_positions_", "positions_shape", -1) // -1 marks an empty slot
            }
        }
        return out
    }

    // -------------------------------------------------------- embeddings

    override fun addAudioEmbedding(codebook: Int, code: Int, into: FloatArray, offset: Int) {
        val at = (codebook * audioRows + code) * hidden
        for (i in 0 until hidden) into[offset + i] += audioEmbedding.get(at + i)
    }

    override fun audioLogits(codebook: Int, hidden: FloatArray): FloatArray =
        OrtSupport.floatsReusable(hidden, hidden.size.toLong(), 1).use { x ->
            matMul.run(mapOf("a" to audioTables[codebook], "x" to x.tensor)).use { it.floats(0) }
        }

    // ---------------------------------------------------------- backbone

    override fun prefill(embeddings: FloatArray, rows: Int): FloatArray {
        val out = OrtSupport.floatsReusable(embeddings, 1, rows.toLong(), hidden.toLong()).use {
            prefill.run(mapOf("inputs_embeds" to it.tensor))
        }
        backbone?.close()
        backbone = out
        val states = out.floats(0)
        return states.copyOfRange(states.size - hidden, states.size)
    }

    override fun step(embedding: FloatArray, position: Int): FloatArray {
        val past = checkNotNull(backbone) { "step before prefill" }
        val out = OrtSupport.floatsReusable(embedding, 1, 1, hidden.toLong()).use { x ->
            OrtSupport.longsReusable(longArrayOf(position.toLong()), 1, 1).use { p ->
                val feed = hashMapOf("inputs_embeds" to x.tensor, "position_ids" to p.tensor)
                for (i in 0 until layers) {
                    feed["past_k_$i"] = past[1 + i] as OnnxTensor
                    feed["past_v_$i"] = past[1 + layers + i] as OnnxTensor
                }
                decodeStep.run(feed)
            }
        }
        past.close()
        backbone = out
        return out.floats(0)
    }

    // ----------------------------------------------------- frame decoder

    override fun startFrame(embeddings: FloatArray): FloatArray =
        frameStep(embeddings, longArrayOf(0, 1), emptyCache, emptyCache)

    override fun continueFrame(embedding: FloatArray, position: Int): FloatArray {
        val past = checkNotNull(frame) { "continueFrame before startFrame" }
        return frameStep(
            embedding, longArrayOf(position.toLong()), past[1] as OnnxTensor, past[2] as OnnxTensor,
        )
    }

    private fun frameStep(x: FloatArray, positions: LongArray, k: OnnxTensor, v: OnnxTensor): FloatArray {
        val rows = positions.size.toLong()
        val out = OrtSupport.floatsReusable(x, 1, rows, hidden.toLong()).use { xInput ->
            OrtSupport.longsReusable(positions, 1, rows).use { p ->
                acoustic.run(
                    mapOf(
                        "token_emb" to xInput.tensor, "position_ids" to p.tensor,
                        "past_k_0" to k, "past_v_0" to v,
                    ),
                )
            }
        }
        frame?.close()
        frame = out
        return out.floats(0)
    }

    // ------------------------------------------------------------- codec

    override fun resetCodec() {
        decoded?.close()
        decoded = null
    }

    override fun decode(codes: IntArray): FloatArray {
        val frames = codes.size / codebooks
        val past = decoded
        val out = OrtSupport.intsReusable(codes, 1, frames.toLong(), codebooks.toLong()).use { c ->
            OrtSupport.intsReusable(intArrayOf(frames), 1).use { n ->
                val feed = hashMapOf("audio_codes" to c.tensor, "audio_code_lengths" to n.tensor)
                for (s in codecStates) {
                    feed[s.input] =
                        if (past == null) codecStart.getValue(s.input) else past.tensor(s.output)
                }
                codec.run(feed)
            }
        }
        past?.close()
        decoded = out

        val audio = out.tensor("audio") // [1, channels, samples]
        val length = out.tensor("audio_lengths").intBuffer.get(0)
        val (_, channels, samples) = audio.info.shape
        val data = audio.floatBuffer
        return FloatArray(length) { i ->
            var sum = 0f
            for (ch in 0 until channels.toInt()) sum += data.get(ch * samples.toInt() + i)
            sum / channels
        }
    }

    override fun terminate() = opened.filterIsInstance<OrtSupport.Session>().forEach { it.terminateActive() }

    override fun close() {
        listOfNotNull(backbone, frame, decoded).forEach { it.close() }
        backbone = null
        frame = null
        decoded = null
        opened.asReversed().forEach { it.close() }
        opened.clear()
    }

    private fun OrtSession.Result.floats(index: Int) = (this[index] as OnnxTensor).toFloats()

    private companion object {
        /**
         * An ONNX model with one node, `y = MatMul(a, x)`: the 16 code tables
         * are multiplied 200 times per second of speech, too often for Kotlin.
         * onnx.helper.make_model(...).SerializeToString(), opset 13.
         */
        val MAT_MUL: ByteArray = (
            "080812003a590a110a01610a017812017922064d61744d756c12016d5a150a01611210" +
            "0a0e0801120a0a0312016e0a031201685a140a0178120f0a0d080112090a031201680a" +
            "02080162140a0179120f0a0d080112090a0312016e0a02080142040a00100d"
            ).chunked(2) { it.toString().toInt(16).toByte() }.toByteArray()
    }
}
