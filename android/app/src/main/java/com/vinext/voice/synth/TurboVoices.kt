package com.vinext.voice.synth

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One VieNeu Turbo preset voice: an x-vector plus the codec frames of a
 * reference clip, [codebooks] codes per frame.
 */
class TurboVoice(val name: String, val speaker: FloatArray, val codes: IntArray, val codebooks: Int) {
    val frames: Int get() = codes.size / codebooks
}

/**
 * The preset voices shipped in assets/voices/turbo_voices.bin, written by
 * scripts/gen_neural_assets.py from the VieNeu SDK (Apache-2.0): `VTV1`, int32
 * header length, JSON header, then per voice float32 LE and uint16 LE codes.
 */
class TurboVoices private constructor(private val voices: Map<String, TurboVoice>) {

    val names: Set<String> get() = voices.keys

    operator fun get(name: String): TurboVoice? = voices[name]

    companion object {
        fun parse(bytes: ByteArray): TurboVoices {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { buf.get(it) }.decodeToString()
            require(magic == "VTV1") { "bad voice file magic: $magic" }
            val header = JSONObject(ByteArray(buf.int).also { buf.get(it) }.decodeToString())
            val speakerDim = header.getInt("speaker_dim")
            val codebooks = header.getInt("codebooks")
            val list = header.getJSONArray("voices")
            val out = LinkedHashMap<String, TurboVoice>()
            for (i in 0 until list.length()) {
                val v = list.getJSONObject(i)
                val name = v.getString("name")
                out[name] = TurboVoice(
                    name,
                    FloatArray(speakerDim) { buf.float },
                    IntArray(v.getInt("frames") * codebooks) { buf.short.toInt() and 0xFFFF },
                    codebooks,
                )
            }
            require(!buf.hasRemaining()) { "trailing bytes in voice file" }
            return TurboVoices(out)
        }
    }
}
