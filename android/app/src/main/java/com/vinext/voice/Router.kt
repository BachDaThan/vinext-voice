package com.vinext.voice

import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/** No voice satisfies the request (mirrors Python's LookupError in router.py). */
class LookupError(message: String) : Exception(message)

/**
 * Voice router — faithful Kotlin port of `router/router.py` (algorithm B in
 * docs/ROUTER.md): hard-filter on language and engine, soft-score gender,
 * region, style, age, explicit preference and the `featured` order, then break
 * ties deterministically by (score desc, engine rank, id).
 *
 * Port contract: `scripts/gen_android_assets.py` emits router_vectors.json
 * from the Python implementation; RouterVectorsTest asserts this class agrees
 * with Python on every vector.
 */
object Router {

    // Soft-attribute weights — must match router/router.py.
    private const val W_GENDER = 6.0
    private const val W_REGION = 4.0
    private const val W_STYLE = 4.0
    private const val W_AGE = 3.0
    private const val W_PREFER = 100.0
    private const val W_FEATURED = 0.1

    // Quality prior used only as a tie-break after the score.
    private val ENGINE_RANK = mapOf(
        "vizipvoice" to 0,
        "kokoro" to 1,
        "piper-vi" to 2,
    )
    private const val ENGINE_RANK_DEFAULT = 9

    /**
     * A voice belongs to its engine *and* to the fast engine it names: the 33
     * Vietnamese voices are rendered by ViZipVoice and can also be spoken by
     * Piper-Vi (`fast_engine`), so `engine = "piper-vi"` must find them rather
     * than return nothing. Mirrors `_engine_matches` in router/router.py.
     */
    fun engineMatches(entry: JSONObject, engine: String): Boolean =
        entry.optString("engine") == engine || entry.optString("fast_engine") == engine

    /** Lowercase and strip Vietnamese diacritics so "Bắc" == "Bac" == "bac".
     *  `đ` (U+0111) has no canonical decomposition and is mapped explicitly. */
    fun fold(value: String): String {
        val lowered = value.lowercase().replace("đ", "d")
        val nfd = Normalizer.normalize(lowered, Normalizer.Form.NFD)
        val sb = StringBuilder(nfd.length)
        for (ch in nfd) {
            val type = Character.getType(ch).toByte()
            if (type != Character.NON_SPACING_MARK &&
                type != Character.ENCLOSING_MARK &&
                type != Character.COMBINING_SPACING_MARK
            ) {
                sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    /** "en" matches "en-US"/"en-GB"; exact fold match otherwise. */
    fun langMatches(requestLang: String, entryLang: String): Boolean {
        val req = fold(requestLang)
        val ent = fold(entryLang)
        return ent == req || ent.startsWith("$req-") || req.startsWith("$ent-")
    }

    private fun score(
        entry: JSONObject,
        lang: String,
        gender: String?,
        region: String?,
        style: String?,
        age: String?,
        engine: String?,
        prefer: List<String>,
    ): Double? {
        if (!langMatches(lang, entry.optString("lang", ""))) return null
        if (engine != null && !engineMatches(entry, engine)) return null

        var s = 0.0
        if (gender != null && !entry.isNull("gender") &&
            fold(gender) == fold(entry.getString("gender"))
        ) s += W_GENDER
        if (region != null && !entry.isNull("region") &&
            fold(region) == fold(entry.getString("region"))
        ) s += W_REGION
        if (style != null && !entry.isNull("style") &&
            fold(style) == fold(entry.getString("style"))
        ) s += W_STYLE
        if (age != null && !entry.isNull("age") &&
            fold(age) == fold(entry.getString("age"))
        ) s += W_AGE
        if (entry.getString("id") in prefer) s += W_PREFER
        if (!entry.isNull("featured")) {
            val featured = entry.getDouble("featured")
            s += (8.0 - minOf(featured, 8.0)) * W_FEATURED
        }
        return s
    }

    /**
     * Return the best voice entry for the request.
     *
     * Throws [LookupError] when the language has no voices and no usable
     * default — never silently returns a wrong-language voice.
     */
    fun pickVoice(
        registry: JSONObject,
        lang: String,
        gender: String? = null,
        region: String? = null,
        style: String? = null,
        age: String? = null,
        engine: String? = null,
        prefer: List<String> = emptyList(),
    ): JSONObject {
        val voices = registry.getJSONArray("voices")
        val scored = ArrayList<Triple<Double, String, JSONObject>>(voices.length())
        for (i in 0 until voices.length()) {
            val entry = voices.getJSONObject(i)
            val s = score(entry, lang, gender, region, style, age, engine, prefer)
                ?: continue
            scored.add(Triple(s, entry.optString("id", ""), entry))
        }

        if (scored.isEmpty()) {
            // Language defaults may fill an over-constrained *soft* request, but
            // an explicit engine is a hard constraint (same as Python).
            if (engine == null) {
                val defaults = registry.optJSONObject("defaults")
                val defaultId = defaults?.optString(fold(lang))?.takeIf { it.isNotEmpty() && !defaults.isNull(fold(lang)) }
                if (defaultId != null) {
                    for (i in 0 until voices.length()) {
                        val entry = voices.getJSONObject(i)
                        if (entry.optString("id") == defaultId) {
                            return JSONObject(entry.toString())
                        }
                    }
                }
            }
            val known = sortedSetOf<String>()
            for (i in 0 until voices.length()) {
                known.add(voices.getJSONObject(i).optString("lang"))
            }
            throw LookupError(
                "no voices for lang=$lang (engine=$engine); known langs: $known",
            )
        }

        scored.sortWith(
            compareByDescending<Triple<Double, String, JSONObject>> { it.first }
                .thenBy { ENGINE_RANK[it.third.optString("engine")] ?: ENGINE_RANK_DEFAULT }
                .thenBy { it.second },
        )
        return JSONObject(scored[0].third.toString())
    }

    /** Default voice id for a language tag, or null when none exists. */
    fun defaultVoiceName(registry: JSONObject, lang: String): String? =
        try {
            pickVoice(registry, lang).getString("id")
        } catch (_: LookupError) {
            null
        }

    /** Locale for a registry `lang` field ("vi", "en-US", "pt-BR", ...). */
    fun localeOf(lang: String): Locale = Locale.forLanguageTag(lang.replace('_', '-'))
}
