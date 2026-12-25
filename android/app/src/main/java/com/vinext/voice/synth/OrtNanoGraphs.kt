package com.vinext.voice.synth

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import java.io.File
import java.nio.ByteBuffer

/** [NanoGraphs] on ONNX Runtime. These floating-point graphs opt into
 *  XNNPACK (arm64 only, see [OrtBackend.providersFor]): nano's small
 *  convolutions map well onto it, and session creation falls back
 *  XNNPACK -> NNAPI -> CPU on any Java-level failure ([OrtSupport.create]).
 *  Desktop JVM parity hosts have no arm64 ABI and stay on CPU.
 *  Every shape is dynamic. */
class OrtNanoGraphs(dir: File, threads: Int) : NanoGraphs {

    private val env = OrtEnvironment.getEnvironment()
    private val opened = ArrayList<OrtSupport.Session>()

    private val textEncoder: OrtSupport.Session
    private val durationPredictor: OrtSupport.Session
    private val vectorEstimator: OrtSupport.Session
    private val codecDecoder: OrtSupport.Session

    init {
        try {
            fun open(name: String) =
                OrtSupport.createSession(
                    File(dir, name).path, threads, useXnnpack = true,
                ).also { opened += it }
            textEncoder = open("text_encoder.onnx")
            durationPredictor = open("duration_predictor.onnx")
            vectorEstimator = open("vector_estimator.onnx")
            codecDecoder = open("codec_decoder.onnx")
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private class Cond(
        val context: OnnxTensor,
        val mask: OnnxTensor,
        val speaker: OnnxTensor,
        val style: OnnxTensor,
    ) : NanoGraphs.Conditioning {
        override fun close() {
            context.close()
            mask.close()
            speaker.close()
            style.close()
        }
    }

    override fun encode(
        ids: LongArray,
        speaker: FloatArray,
        style: FloatArray,
    ): NanoGraphs.Conditioning {
        val styleTensor = OrtSupport.floats(style, 1, STYLE_ROWS, style.size.toLong() / STYLE_ROWS)
        val context = OrtSupport.longs(ids, 1, ids.size.toLong()).use { idTensor ->
            textEncoder.run(mapOf("ids" to idTensor, "style" to styleTensor)).use { r ->
                val out = r[0] as OnnxTensor
                OrtSupport.floats(out.toFloats(), *out.info.shape)
            }
        }
        // No padding here, so every position is valid.
        val valid = ByteBuffer.allocateDirect(ids.size)
        repeat(ids.size) { valid.put(1) }
        valid.rewind()
        return Cond(
            context = context,
            mask = OnnxTensor.createTensor(
                env, valid, longArrayOf(1, ids.size.toLong()), OnnxJavaType.BOOL,
            ),
            speaker = OrtSupport.floats(speaker, 1, speaker.size.toLong()),
            style = styleTensor,
        )
    }

    override fun logDuration(cond: NanoGraphs.Conditioning): Float {
        val c = cond as Cond
        return durationPredictor.run(
            mapOf("ctx" to c.context, "ctx_mask" to c.mask, "spk" to c.speaker),
        ).use { (it[0] as OnnxTensor).floatBuffer.get(0) }
    }

    override fun velocity(
        x: FloatArray,
        frames: Int,
        t: Float,
        cond: NanoGraphs.Conditioning,
    ): FloatArray {
        val c = cond as Cond
        return latent(x, frames).use { xInput ->
            OrtSupport.floatsReusable(floatArrayOf(t), 1).use { tInput ->
                vectorEstimator.run(
                    mapOf(
                        "x" to xInput.tensor, "t" to tInput.tensor, "ctx" to c.context,
                        "ctx_mask" to c.mask, "spk" to c.speaker, "style" to c.style,
                    ),
                ).use { (it[0] as OnnxTensor).toFloats() }
            }
        }
    }

    override fun decode(x: FloatArray, frames: Int): FloatArray =
        latent(x, frames).use { xInput ->
            codecDecoder.run(mapOf("x" to xInput.tensor)).use { (it[0] as OnnxTensor).toFloats() }
        }

    override fun terminate() = opened.forEach { it.terminateActive() }

    override fun close() {
        opened.forEach { it.close() }
        opened.clear()
    }

    private fun latent(x: FloatArray, frames: Int) =
        OrtSupport.floatsReusable(x, 1, NanoSynthesizer.LATENT_DIM.toLong(), frames.toLong())

    private companion object {
        const val STYLE_ROWS = 50L
    }
}
