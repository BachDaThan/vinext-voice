package com.vinext.voice

import org.json.JSONObject

/**
 * Game/anime term expansion — Kotlin port of `scripts/vi_text.py::
 * expand_pronunciation` over the SAME dictionary (assets/pronunciation_dict.json,
 * synced from voices/pronunciation_dict.json by scripts/gen_android_assets.py).
 *
 * Contract (PronunciationVectorsTest vs Python-generated vectors):
 *  - whole-token match, case-insensitive, word-boundary guarded
 *    (`(?<![A-Za-z0-9])term(?![A-Za-z0-9])`),
 *  - longest term first (onii-chan wins over any prefix),
 *  - cue tags / whitespace / punctuation preserved verbatim,
 *  - idempotent for readings that contain no dictionary terms.
 *
 * Applied BEFORE chunking + G2P so the Vietnamese voice reads "hát pê"
 * instead of spelling H-P.
 */
class Pronunciation(private val entries: Map<String, String>) {

    /** Longest-first once at load — expansion itself must not re-sort. */
    private val ordered: List<Pair<String, String>> =
        entries.entries
            .filter { (term, reading) -> term.isNotEmpty() && reading != term }
            .sortedByDescending { it.key.length }
            .map { it.key to it.value }

    fun expand(text: String): String {
        var out = text
        for ((term, reading) in ordered) {
            val pattern = Regex(
                "(?<![A-Za-z0-9])${Regex.escape(term)}(?![A-Za-z0-9])",
                RegexOption.IGNORE_CASE,
            )
            out = pattern.replace(out, reading)
        }
        return out
    }

    val size: Int get() = entries.size

    companion object {
        const val SCHEMA = "vinext-voice.pron/1"

        fun fromJson(json: String): Pronunciation {
            val root = JSONObject(json)
            require(root.optString("schema") == SCHEMA) {
                "unsupported pronunciation schema: ${root.optString("schema")}"
            }
            val obj = root.getJSONObject("entries")
            val map = HashMap<String, String>(obj.length() * 2)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.getString(k)
            }
            return Pronunciation(map)
        }

        fun fromAssets(context: android.content.Context): Pronunciation =
            context.assets.open("pronunciation_dict.json").use {
                fromJson(it.readBytes().decodeToString())
            }
    }
}
