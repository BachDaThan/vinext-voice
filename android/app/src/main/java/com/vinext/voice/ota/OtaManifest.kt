package com.vinext.voice.ota

import com.vinext.voice.synth.VoiceDsp
import org.json.JSONObject

/**
 * The manifest a Data-Only OTA update is allowed to install, and the checks it
 * must pass before a single byte reaches `filesDir`.
 *
 * "Data-only" is not a comment, it is [OtaFile.allowed]: the list of paths is
 * closed (the registry, the pack JSONs, one dictionary delta),
 * and any executable or code-carrying artifact — `.so`, `.dex`, `.apk`, `.jar`,
 * `.aar`, `.zip`, `.odex`, `.vdex` — is refused by name, by extension and by
 * magic bytes. An update can therefore change voices and dictionary entries and
 * nothing else: it can never add code that the Play-Store review never saw.
 *
 * The manifest itself arrives over the network, so it is treated as untrusted:
 * [parse] rejects unknown schema versions, absolute or escaping paths, duplicate
 * entries, sizes that do not match the payload budget, and hashes that are not
 * 64 lowercase hex characters.
 */
object OtaManifest {

    /** Only this schema is understood; a newer one fails closed. */
    const val SCHEMA = "vinext-voice.ota/1"

    /** Bumped only by this file; the app refuses anything else. */
    const val MAX_PAYLOAD_BYTES = 4L * 1024 * 1024

    /** A pack is 20–40 KB; anything this large is not a pack. */
    const val MAX_FILE_BYTES = 2L * 1024 * 1024

    private val ALLOWED_PREFIX = listOf("voices/registry.json", "voices/packs/", "voices/dictionary")

    private val ALLOWED_EXT = listOf(".json", ".vndelta")

    /** Executables and archives: refused even if a path looked innocent. */
    private val BANNED_EXT = listOf(
        ".so", ".dex", ".apk", ".jar", ".aar", ".zip", ".odex", ".vdex", ".oat", ".bin", ".elf",
    )

    /** What a file is for; the updater validates each kind its own way. */
    enum class Kind { REGISTRY, PACK, DICTIONARY }

    class OtaFile(
        val path: String,
        val sha256: String,
        val bytes: Long,
        val kind: Kind,
        /** Base64 SLH-DSA certificate, only for a [Kind.DICTIONARY] delta. */
        val cert: String? = null,
        val publicKey: String? = null,
    )

    class Manifest(
        val schema: String,
        val files: List<OtaFile>,
    ) {
        val registry: OtaFile? get() = files.firstOrNull { it.kind == Kind.REGISTRY }
        val packs: List<OtaFile> get() = files.filter { it.kind == Kind.PACK }
        val dictionary: OtaFile? get() = files.firstOrNull { it.kind == Kind.DICTIONARY }
        val totalBytes: Long get() = files.sumOf { it.bytes }

        fun file(path: String): OtaFile? = files.firstOrNull { it.path == path }
    }

    /** Thrown for anything the updater must not install. */
    class Rejected(message: String) : Exception(message)

    /**
     * Parse and fully validate a manifest. Returns a [Manifest] or throws
     * [Rejected]; there is no "best effort" mode, because a half-understood
     * manifest is how a phone ends up with no voices at all.
     */
    fun parse(text: String): Manifest {
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw Rejected("manifest is not JSON: ${e.message}")
        }
        val schema = root.optString("schema")
        if (schema != SCHEMA) throw Rejected("manifest schema '$schema' is not $SCHEMA")
        val array = root.optJSONArray("files") ?: throw Rejected("manifest has no files")
        if (array.length() == 0) throw Rejected("manifest has no files")
        val files = ArrayList<OtaFile>(array.length())
        for (i in 0 until array.length()) {
            files += entry(array.optJSONObject(i) ?: throw Rejected("files[$i] is not an object"))
        }
        val paths = files.map { it.path }
        if (paths.size != paths.toSet().size) throw Rejected("duplicate paths in manifest")
        if (files.count { it.kind == Kind.REGISTRY } > 1) throw Rejected("more than one registry")
        if (files.count { it.kind == Kind.DICTIONARY } > 1) throw Rejected("more than one dictionary")
        val manifest = Manifest(schema, files)
        if (manifest.totalBytes > MAX_PAYLOAD_BYTES) {
            throw Rejected("payload ${manifest.totalBytes} B over the $MAX_PAYLOAD_BYTES B budget")
        }
        return manifest
    }

    private fun entry(o: JSONObject): OtaFile {
        val path = o.optString("path")
        checkPath(path)
        val sha = o.optString("sha256")
        if (sha.length != 64 || !sha.all { it in "0123456789abcdef" }) {
            throw Rejected("$path: sha256 is not 64 lowercase hex characters")
        }
        val bytes = o.optLong("bytes", -1L)
        if (bytes <= 0 || bytes > MAX_FILE_BYTES) {
            throw Rejected("$path: size $bytes B outside 1..$MAX_FILE_BYTES")
        }
        val kind = when {
            path == "voices/registry.json" -> Kind.REGISTRY
            path.startsWith("voices/packs/") -> Kind.PACK
            else -> Kind.DICTIONARY
        }
        val cert = o.optString("cert").takeIf { it.isNotEmpty() }
        val key = o.optString("public_key").takeIf { it.isNotEmpty() }
        if (kind == Kind.DICTIONARY && (cert == null || key == null)) {
            throw Rejected("$path: a dictionary delta needs a certificate and a public key")
        }
        if (kind != Kind.DICTIONARY && (cert != null || key != null)) {
            throw Rejected("$path: only a dictionary delta may carry a certificate")
        }
        return OtaFile(path, sha, bytes, kind, cert, key)
    }

    /** Paths are closed: prefix, extension and no traversal. */
    private fun checkPath(path: String) {
        if (path.isEmpty()) throw Rejected("empty path")
        if (path.startsWith("/") || path.contains("..") || path.contains('\\')) {
            throw Rejected("$path: not a relative path inside the app")
        }
        if (path.contains("://")) throw Rejected("$path: a path, not a URL")
        val lower = path.lowercase()
        if (BANNED_EXT.any { lower.endsWith(it) }) {
            throw Rejected("$path: executable or archive files are never installed")
        }
        if (ALLOWED_EXT.none { lower.endsWith(it) }) {
            throw Rejected("$path: only JSON data and dictionary deltas are installed")
        }
        if (ALLOWED_PREFIX.none { path.startsWith(it) }) {
            throw Rejected("$path: outside the updatable data set")
        }
    }

    /**
     * The first bytes of [data] must not be an executable or an archive: a
     * manifest is written by a human and can be wrong (or malicious), so the
     * content decides too, not just the name.
     */
    fun checkMagic(path: String, data: ByteArray) {
        fun startsWith(vararg bytes: Int): Boolean =
            data.size >= bytes.size && bytes.indices.all { data[it].toInt() and 0xFF == bytes[it] }
        val code = startsWith(0x7F, 0x45, 0x4C, 0x46) || // ELF
            startsWith(0x64, 0x65, 0x78, 0x0A) || // dex
            startsWith(0x50, 0x4B, 0x03, 0x04) || // zip/apk/aar/jar
            startsWith(0x4D, 0x5A) // PE
        if (code) throw Rejected("$path: payload is an executable/archive, not data")
    }

    /** A registry must still be a registry: engines, voices, licenses, defaults. */
    fun validateRegistry(data: ByteArray, allowedEngines: Collection<String>) {
        val root = json("voices/registry.json", data)
        // 11.0 spells `engines` as an object keyed by engine id (repo,
        // license, sample_rate, default_voice); older registries used an
        // array of {id, license}. Both are held to the same rules, so a
        // registry is never rejected (or accepted) because of its shape.
        val listed = ArrayList<Pair<String, JSONObject>>()
        root.optJSONArray("engines")?.let { array ->
            for (i in 0 until array.length()) {
                val engine = array.optJSONObject(i) ?: continue
                listed += engine.optString("id") to engine
            }
        }
        root.optJSONObject("engines")?.let { map ->
            val keys = map.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                listed += id to (map.optJSONObject(id) ?: JSONObject())
            }
        }
        if (listed.isEmpty()) throw Rejected("registry has no engines")
        for ((id, engine) in listed) {
            if (id !in allowedEngines) throw Rejected("registry engine '$id' is not installed")
            val license = engine.optString("license")
            if (license !in LICENSES) throw Rejected("engine '$id' license '$license' is not allowed")
        }
        val voices = root.optJSONArray("voices") ?: throw Rejected("registry has no voices")
        if (voices.length() < 50) throw Rejected("registry has only ${voices.length()} voices")
        val ids = HashSet<String>()
        for (i in 0 until voices.length()) {
            val voice = voices.optJSONObject(i) ?: throw Rejected("voices[$i] is not an object")
            val id = voice.optString("id")
            if (id.isEmpty() || ':' !in id) throw Rejected("voice without a stable id")
            if (!ids.add(id)) throw Rejected("duplicate voice id $id")
            val engine = voice.optString("engine")
            if (engine !in allowedEngines) throw Rejected("$id: engine '$engine' is not installed")
            if (voice.optString("license") !in LICENSES) throw Rejected("$id: license not allowed")
            if (voice.optJSONObject("dsp") != null) seed(id, voice.optJSONObject("dsp")!!)
        }
        val defaults = root.optJSONObject("defaults") ?: throw Rejected("registry has no defaults")
        for (lang in defaults.keys()) {
            if (defaults.optString(lang) !in ids) throw Rejected("default '$lang' is not a voice")
        }
    }

    /** A pack must be a pack: its own id, and every seed inside SAFE_DSP_LIMITS. */
    fun validatePack(expectedId: String, data: ByteArray) {
        val root = json("$expectedId.json", data)
        val id = root.optString("id")
        if (id != expectedId) throw Rejected("pack '$id' is not '$expectedId'")
        val voices = root.optJSONArray("voices") ?: throw Rejected("pack $id has no voices")
        if (voices.length() == 0) throw Rejected("pack $id has no voices")
        if (voices.length() > 200) throw Rejected("pack $id has ${voices.length()} seeds")
        for (i in 0 until voices.length()) {
            val voice = voices.optJSONObject(i) ?: throw Rejected("$id/voices[$i] is not an object")
            seed("$id/${voice.optString("id")}", voice.optJSONObject("dsp") ?: JSONObject())
        }
    }

    /**
     * Seeds are compared with what [VoiceDsp.fromSeed] would produce: if the
     * parser had to clamp anything, the seed is out of SAFE_DSP_LIMITS and the
     * whole update is refused instead of being silently softened.
     */
    private fun seed(owner: String, dsp: JSONObject) {
        val parsed = VoiceDsp.fromSeed(dsp)
        val wanted = listOf(
            "pitch_st" to parsed.pitchSemitones,
            "speed" to parsed.speed,
            "brightness_db" to parsed.brightnessDb,
            "reverb_mix" to parsed.reverbMix,
        )
        for ((key, value) in wanted) {
            if (!dsp.has(key)) continue
            val given = dsp.optDouble(key, value)
            if (given.isNaN() || kotlin.math.abs(given - value) > 1e-9) {
                throw Rejected("$owner: $key=$given is outside SAFE_DSP_LIMITS")
            }
        }
    }

    private fun json(name: String, data: ByteArray): JSONObject = try {
        JSONObject(data.decodeToString())
    } catch (e: Exception) {
        throw Rejected("$name is not JSON: ${e.message}")
    }

    /** Licenses the repository is allowed to ship (LICENSES.md). */
    val LICENSES = setOf("Apache-2.0", "MIT", "CC-BY-4.0")
}
