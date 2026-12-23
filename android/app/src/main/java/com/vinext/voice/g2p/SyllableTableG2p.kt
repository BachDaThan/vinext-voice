package com.vinext.voice.g2p

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Vietnamese G2P = pure-Kotlin lookup over a generated syllable table.
 *
 * Why a table and not a port of sea-g2p's rules: sea-g2p 0.13.0 is a Rust
 * core (`sea_g2p_rs.abi3.so`) whose rule set is not open for direct porting;
 * instead `scripts/gen_android_assets.py` runs the real sea-g2p over a
 * harvested syllable space (scripts/data/vi_rimes.json, 16,284 syllables
 * after tone composition) and gates the result with:
 *
 *   1. an orthography round-trip (92 words: strip tone -> split onset/rime ->
 *      re-place tone must reproduce the exact glyph), and
 *   2. mirror parity: the algorithm below, implemented first in Python,
 *      must reproduce sea-g2p byte-for-byte on 49 sentences (49/49 at the
 *      time of generation).
 *
 * The runtime algorithm (keep in sync with `mirror_phonemize` /
 * `_lookup_token` in scripts/gen_android_assets.py):
 *
 *   - NFC-normalize the input (sea-g2p does NOT normalize NFD input itself —
 *     verified, so Kotlin must);
 *   - split into letter runs (`\p{L}+`) and non-letters; non-letters pass
 *     through verbatim (spaces, punctuation — sea-g2p does the same);
 *   - lookup: exact key, then lowercase key;
 *   - else greedy longest-syllable decomposition, max 6 letters per piece,
 *     pieces joined with a single space;
 *   - else emit the raw characters.
 *
 * `prefer_vi` from sea-g2p is baked into the generated table (syllables that
 * also exist in English, e.g. "to"/"bay"/"non", carry the Vietnamese
 * reading).
 */
class SyllableTableG2p(private val table: Map<String, String>) : G2p {

    override fun convert(text: String): String {
        val nfc = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC)
        val sb = StringBuilder(nfc.length + 16)
        var pos = 0
        for (m in LETTER_RUN.findAll(nfc)) {
            if (m.range.first > pos) sb.append(nfc, pos, m.range.first)
            sb.append(lookup(m.value))
            pos = m.range.last + 1
        }
        if (pos < nfc.length) sb.append(nfc, pos, nfc.length)
        return sb.toString()
    }

    private fun lookup(token: String): String {
        table[token]?.let { return it }
        table[token.lowercase()]?.let { return it }
        // Greedy longest-syllable decomposition (VN syllable <= 6 letters NFC).
        val parts = ArrayList<String>()
        var i = 0
        val n = token.length
        while (i < n) {
            var matched = false
            var j = minOf(n, i + 6)
            while (j > i) {
                val piece = token.substring(i, j)
                val ph = table[piece] ?: table[piece.lowercase()]
                if (ph != null) {
                    parts.add(ph)
                    i = j
                    matched = true
                    break
                }
                j--
            }
            if (!matched) {
                parts.add(token[i].toString())
                i++
            }
        }
        return when {
            parts.isEmpty() -> token
            parts.size == 1 -> parts[0]
            else -> parts.joinToString(" ")
        }
    }

    companion object {
        // Python `[^\W\d_]` == Unicode letters (excludes digits/underscore).
        private val LETTER_RUN = Regex("[\\p{L}]+")

        /**
         * Load the table shipped in assets/g2p/. The source file is
         * `vi_syllables.json.gz`, but AGP un-gzips `.gz` assets while merging
         * and drops the suffix, so inside the APK it is plain JSON.
         */
        fun fromAssets(context: Context): SyllableTableG2p =
            context.assets.open("g2p/vi_syllables.json").use {
                fromJson(it.readBytes().decodeToString())
            }

        fun fromStream(input: InputStream): SyllableTableG2p {
            val json = GZIPInputStream(input).use { it.readBytes().decodeToString() }
            return fromJson(json)
        }

        fun fromJson(json: String): SyllableTableG2p {
            val obj = JSONObject(json)
            val table = HashMap<String, String>(obj.length() * 2)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                table[k] = obj.getString(k)
            }
            return SyllableTableG2p(table)
        }

        /** Resolve the asset file from unit tests (cwd = module or repo root). */
        fun fromAssetFile(file: File): SyllableTableG2p =
            file.inputStream().use { fromStream(it) }
    }
}
