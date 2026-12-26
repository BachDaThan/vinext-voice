package com.vinext.voice.synth

import java.io.File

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
