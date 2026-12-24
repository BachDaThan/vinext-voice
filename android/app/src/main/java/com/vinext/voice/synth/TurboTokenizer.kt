package com.vinext.voice.synth

import org.json.JSONObject
import java.text.Normalizer

/**
 * The byte-level BPE of VieNeu Turbo's `tokenizer.json` (HuggingFace
 * `tokenizers` format). TurboModelParityTest compares it with that library.
 */
class TurboTokenizer(
    private val vocab: Map<String, Int>,
    merges: List<Pair<String, String>>,
    special: Map<String, Int>,
) {
    private val ranks = merges.withIndex().associate { (rank, pair) -> pair to rank }
    private val special = special.entries.sortedByDescending { it.key.length }
    private val unknown = vocab["<|unk|>"]

    fun encode(text: String): IntArray {
        val out = ArrayList<Int>(text.length + 8)
        var i = 0
        var plainFrom = 0
        while (i < text.length) {
            val token = if (text[i] == '<') special.firstOrNull { text.startsWith(it.key, i) } else null
            if (token == null) {
                i++
                continue
            }
            encodePlain(text.substring(plainFrom, i), out)
            out += token.value
            i += token.key.length
            plainFrom = i
        }
        encodePlain(text.substring(plainFrom), out)
        return out.toIntArray()
    }

    private fun encodePlain(text: String, out: MutableList<Int>) {
        val nfc = Normalizer.normalize(text, Normalizer.Form.NFC)
        for (word in WORDS.findAll(nfc)) {
            val parts = word.value.toByteArray().mapTo(ArrayList()) { BYTE_CHARS[it.toInt() and 0xFF].toString() }
            while (parts.size > 1) {
                val at = (0 until parts.lastIndex)
                    .minByOrNull { ranks[parts[it] to parts[it + 1]] ?: Int.MAX_VALUE } ?: break
                if (parts[at] to parts[at + 1] !in ranks) break
                parts[at] += parts.removeAt(at + 1)
            }
            parts.forEach { p -> (vocab[p] ?: unknown)?.let { out += it } }
        }
    }

    companion object {
        /** The `Split` pre-tokenizer; `ByteLevel` then maps bytes to characters. */
        private val WORDS = Regex(
            "(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\\r\\n\\p{L}\\p{N}]?\\p{L}+|\\p{N}|" +
                " ?[^\\s\\p{L}\\p{N}]+[\\r\\n]*|\\s*[\\r\\n]+|\\s+(?!\\S)|\\s+",
        )

        /** GPT-2's reversible byte alphabet: printable bytes stay themselves. */
        private val BYTE_CHARS = CharArray(256).also { table ->
            var next = 256
            for (b in 0..255) {
                val printable = b in 0x21..0x7E || b in 0xA1..0xAC || b in 0xAE..0xFF
                table[b] = (if (printable) b else next++).toChar()
            }
        }

        fun fromJson(json: String): TurboTokenizer {
            val root = JSONObject(json)
            val model = root.getJSONObject("model")
            val vocab = model.getJSONObject("vocab")
            val merges = model.getJSONArray("merges")
            val added = root.getJSONArray("added_tokens")
            return TurboTokenizer(
                vocab = vocab.keys().asSequence().associateWith { vocab.getInt(it) },
                merges = (0 until merges.length()).map {
                    // Old files store "a b", newer ones ["a", "b"].
                    val pair = merges.optJSONArray(it)
                    if (pair != null) pair.getString(0) to pair.getString(1)
                    else merges.getString(it).split(' ').let { (a, b) -> a to b }
                },
                special = (0 until added.length()).map { added.getJSONObject(it) }
                    .associate { it.getString("content") to it.getInt("id") },
            )
        }
    }
}
