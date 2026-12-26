package com.vinext.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** One entry of voices/registry.json (schema `vinext-voice.registry/1`). */
data class RegistryVoice(
    val id: String,
    val engine: String,
    val name: String,
    val voice: String,
    val lang: String,
    val gender: String?,
    val region: String?,
    val style: String?,
    val age: String?,
    val license: String,
    val description: String,
    val source: String,
    val featured: Int?,
    /** Position in the engine's preset table (ViZipVoice: 0..29). */
    val presetIndex: Int? = null,
    /** True when the voice can start from a user's 3–8 s reference clip. */
    val clone: Boolean = false,
    /** The one-pass engine offered as the speed alternative (Piper-Vi). */
    val fastEngine: String? = null,
    /** Ids written by older releases, still accepted on input. */
    val aliases: List<String> = emptyList(),
) {
    val locale: Locale get() {
        val parsed = Router.localeOf(lang)
        // The registry stores Vietnamese as "vi"; Android callers and the
        // dubbing app should see the full vi-VN tag, not a language-only locale.
        return if (parsed.language == "vi" && parsed.country.isEmpty()) {
            Locale("vi", "VN")
        } else {
            parsed
        }
    }

    /** Stable id aliases remain accepted, while the Android-visible name also
     *  says which engine and, when known, the speaker's gender and age. */
    val platformName: String get() = buildString {
        if (id.contains(engine, ignoreCase = true)) append(id) else append("$engine:$id")
        when (gender) {
            "male" -> append(" · Nam")
            "female" -> append(" · Nữ")
        }
        when (age) {
            "child" -> append(" · Trẻ em")
            "teen", "teens" -> append(" · Thiếu niên")
            "adult" -> append(" · Trưởng thành")
            "elder", "old" -> append(" · Già")
        }
    }

    /** Android `Voice` features: gender as a feature string (5-arg ctor,
     *  API 21) plus age/style when the registry provides them. */
    fun features(): Set<String> {
        val out = HashSet<String>()
        if (gender != null) out.add("gender_$gender")
        if (age != null) out.add("age_$age")
        if (style != null) out.add("style_$style")
        return out
    }

    fun toAndroidVoice(installed: Boolean): Voice = Voice(
        platformName, locale, Voice.QUALITY_VERY_HIGH, Voice.LATENCY_HIGH,
        /* requiresNetworkConnection = */ false,
        if (installed) features()
        else features() + TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED,
    )

    companion object {
        fun fromJson(o: JSONObject): RegistryVoice = RegistryVoice(
            id = o.getString("id"),
            engine = o.getString("engine"),
            name = o.optString("name", o.getString("id")),
            voice = o.optString("voice", ""),
            lang = o.getString("lang"),
            gender = o.optStringOrNull("gender"),
            region = o.optStringOrNull("region"),
            style = o.optStringOrNull("style"),
            age = o.optStringOrNull("age"),
            license = o.optString("license", ""),
            description = o.optString("description", ""),
            source = o.optString("source", ""),
            featured = if (o.isNull("featured")) null else o.getInt("featured"),
            presetIndex = if (o.isNull("preset_index")) null else o.optInt("preset_index").takeIf { it >= 0 },
            clone = o.optBoolean("clone", false),
            fastEngine = o.optStringOrNull("fast_engine"),
            aliases = o.optJSONArray("aliases")?.let { array ->
                (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotEmpty) }
            } ?: emptyList(),
        )

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
    }
}

/** A voice pack the app can download: a small JSON of DSP seeds. */
data class RegistryPack(
    val id: String,
    val file: String, // path in the repository
    val title: String,
    val genre: String, // see VoiceFilter
    val count: Int,
    val license: String,
)

/**
 * Android-side view of voices/registry.json — the same 90-voice registry the
 * Python router uses (assets/voices/registry.json is synced from
 * voices/registry.json by scripts/gen_android_assets.py, so both sides route
 * on identical data; VoiceRegistryTest asserts the invariants).
 */
class VoiceRegistry private constructor(private val root: JSONObject) {

    val voices: List<RegistryVoice> = (0 until root.getJSONArray("voices").length())
        .map { RegistryVoice.fromJson(root.getJSONArray("voices").getJSONObject(it)) }

    val packs: List<RegistryPack> = root.optJSONArray("packs").let { packs ->
        (0 until (packs?.length() ?: 0)).map { packs!!.getJSONObject(it) }.map {
            RegistryPack(
                id = it.getString("id"), file = it.getString("file"), title = it.getString("title"),
                genre = it.optString("genre"), count = it.getInt("count"), license = it.getString("license"),
            )
        }
    }

    private val byId: Map<String, RegistryVoice> = voices.associateBy { it.id }

    fun byId(id: String): RegistryVoice? = byId[id]

    fun defaults(): Map<String, String> {
        val d = root.optJSONObject("defaults") ?: return emptyMap()
        val out = HashMap<String, String>()
        val keys = d.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = d.getString(k)
        }
        return out
    }

    fun langMatches(tag: String): Boolean = voices.any { Router.langMatches(tag, it.lang) }

    /** License of an engine as declared in the registry's `engines` block. */
    fun enginesLicense(engineId: String): String? =
        root.optJSONObject("engines")?.optJSONObject(engineId)?.optString("license")
            ?.takeIf { it.isNotEmpty() }

    /**
     * The speaker an engine ships when the catalogue lists no voices for it.
     *
     * Piper-Vi is a one-speaker fast engine declared only in `engines` (repo,
     * model_path, default_voice), so `piper-vi:<default_voice>` has no entry in
     * `voices`. The stand-in and the pack seeds need it anyway: without it the
     * battery-saver fallback had nothing to render and `voiceFor()` answered
     * with a voice of another engine, which `speak()` then could not acquire.
     * Engines with a catalogue return null — the catalogue is the answer.
     */
    fun soloVoice(engineId: String): RegistryVoice? {
        if (voices.any { it.engine == engineId }) return null
        val spec = root.optJSONObject("engines")?.optJSONObject(engineId) ?: return null
        val key = spec.optString("default_voice").takeIf { it.isNotEmpty() } ?: return null
        byId["$engineId:$key"]?.let { return it }
        return solo[engineId + key] ?: RegistryVoice(
            id = "$engineId:$key",
            engine = engineId,
            name = key,
            voice = key,
            // Every catalogue-less engine today is the Vietnamese fast one.
            lang = "vi",
            gender = null,
            region = null,
            style = null,
            age = null,
            license = spec.optString("license", ""),
            description = "fast fallback speaker",
            source = spec.optString("repo", ""),
            featured = null,
        ).also { solo[engineId + key] = it }
    }

    private val solo = java.util.concurrent.ConcurrentHashMap<String, RegistryVoice>()

    /** The raw registry JSON for [Router] (copy — Router must not mutate). */
    fun jsonForRouting(): JSONObject = JSONObject(root.toString())

    companion object {
        const val SCHEMA = "vinext-voice.registry/1"

        fun fromJson(json: String): VoiceRegistry {
            val root = JSONObject(json)
            val schema = root.optString("schema")
            require(schema == SCHEMA) { "unsupported registry schema: $schema" }
            return VoiceRegistry(root)
        }

        /** Load the asset copy shipped inside the APK. */
        fun fromAssets(context: Context): VoiceRegistry =
            context.assets.open("voices/registry.json").use { input ->
                fromJson(input.readBytes().decodeToString())
            }
    }
}
